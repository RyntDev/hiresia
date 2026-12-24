package com.hiresia.audioplayer.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.hiresia.audioplayer.R
import com.hiresia.audioplayer.databinding.BottomSheetAudioOutputBinding
import com.hiresia.audioplayer.engine.AudioPlayerController
import com.hiresia.audioplayer.engine.PlaybackState
import com.hiresia.audioplayer.native.AudioUtilsJNI
import com.hiresia.audioplayer.repository.AppLanguageManager
import com.hiresia.audioplayer.repository.AppLanguageManager.tr
import com.hiresia.audioplayer.repository.AudioSettingsRepository
import com.hiresia.audioplayer.repository.EffectiveVolumeType
import com.hiresia.audioplayer.repository.StoragePathUtils
import com.hiresia.audioplayer.usb.UsbAudioDeviceManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.util.Locale

object AudioOutputBottomSheet {

    private fun formatKhz(rateHz: Int): String {
        val khz = rateHz / 1000.0
        return if (khz % 1.0 == 0.0) "${khz.toInt()} kHz" else String.format(Locale.US, "%.1f kHz", khz)
    }

    fun show(context: Context) {
        val dialog = BottomSheetDialog(context, R.style.Theme_Hiresia)
        val binding = BottomSheetAudioOutputBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)

        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val scheme = AudioSettingsRepository.getCurrentScheme()
        val accentCsl = ColorStateList.valueOf(scheme.accent)

        binding.root.backgroundTintList = ColorStateList.valueOf(scheme.surface)
        binding.viewDragHandle.backgroundTintList = ColorStateList.valueOf(scheme.line)
        binding.viewSheetDivider.backgroundTintList = ColorStateList.valueOf(scheme.line)

        binding.tvSheetBitPerfectBadge.backgroundTintList = accentCsl
        binding.tvSheetBitPerfectBadge.setTextColor(scheme.onAccent)
        binding.btnSheetClose.imageTintList = ColorStateList.valueOf(scheme.muted)

        listOf(
            binding.lineNode1,
            binding.lineNode2,
            binding.lineNode3,
            binding.lineNode4,
            binding.lineNode5
        ).forEach {
            it.backgroundTintList = ColorStateList.valueOf(scheme.line)
        }

        binding.btnSheetClose.setOnClickListener {
            dialog.dismiss()
        }

        AudioPlayerController.refreshSignalPathState()
        val dialogScope = CoroutineScope(Dispatchers.Main + Job())

        fun updateUi(state: PlaybackState) {
            val track = state.currentTrack
            val dac = UsbAudioDeviceManager.connectedDac.value
            val isUsbConnected = (dac != null)
            val isUsbDirect = state.isUsbExclusive && isUsbConnected

            // Read live ground-truth telemetry straight from the C++20 AudioEngine
            val isActuallyBp = try { AudioUtilsJNI.AudioServer_isActuallyBitPerfect() } catch (_: Exception) { state.isActuallyBitPerfect }
            val isDspActive = try { AudioUtilsJNI.AudioServer_isDspProcessingActive() } catch (_: Exception) { state.isDspActive }
            val isResampling = try { AudioUtilsJNI.AudioServer_isResamplingActive() } catch (_: Exception) { state.isResampling }
            val isDownQuant = try { AudioUtilsJNI.AudioServer_isDownQuantizing() } catch (_: Exception) { state.isDownQuantizing }
            val outBitDepth = try { AudioUtilsJNI.AudioServer_getActualOutputBitDepth() } catch (_: Exception) { state.actualOutputBitDepth }
            val outFmtCode = try { AudioUtilsJNI.AudioServer_getActualOutputFormatCode() } catch (_: Exception) { state.actualOutputFormatCode }
            val usbSubslot = try { AudioUtilsJNI.AudioServer_getActualUsbSubslotBytes() } catch (_: Exception) { 0 }
            val isDsdBitstream = track?.isDsd == true && (outFmtCode == 1 || outFmtCode == 2)

            // 1. Top Honest Signal Path Badge (Roon/UAPP-grade — NEVER claims Bit-Perfect when DSP/OS Mixer/Resampling is active!)
            binding.tvSheetBitPerfectBadge.text = when {
                isActuallyBp && outFmtCode == 2 -> "BIT-PERFECT • NATIVE DSD"
                isActuallyBp && outFmtCode == 1 -> "BIT-PERFECT • DoP"
                isActuallyBp -> "BIT-PERFECT"
                isUsbDirect && isDspActive && isResampling -> "64-BIT DSP & SINC • USB"
                isUsbDirect && isDspActive -> "64-BIT DSP • USB DIRECT"
                isUsbDirect && isResampling -> "64-BIT SINC • USB DIRECT"
                isUsbDirect && isDownQuant -> "64-BIT DITHER • USB DIRECT"
                isUsbDirect -> "USB DIRECT"
                isDspActive -> "ANDROID AUDIO • 64-BIT DSP"
                isResampling -> "ANDROID AUDIO • 64-BIT SINC"
                else -> "ANDROID AUDIO • AAUDIO"
            }
            binding.tvSheetBitPerfectBadge.backgroundTintList = accentCsl
            binding.tvSheetBitPerfectBadge.setTextColor(scheme.onAccent)

            binding.tvSourceFormatDetails.setTextColor(scheme.accent)
            binding.tvEngineProcessing.setTextColor(scheme.accent)
            binding.tvVolumeMode.setTextColor(scheme.accent)
            binding.tvOutputFormat.setTextColor(scheme.accent)

            // 2. Node 1: Audio Source
            val rawPath = track?.rawPath?.takeIf { it.isNotEmpty() } ?: track?.path ?: tr("Belum ada trek yang diputar", "No track playing")
            binding.tvSourcePath.text = "Path: ${StoragePathUtils.getDisplayablePath(context, rawPath)}"

            val isSourceActive = track != null
            setNodeActive(binding.layoutNodeSourceCircle, binding.ivNodeSourceIcon, isSourceActive, context)

            if (track != null) {
                if (track.isDsd) {
                    val mhz = String.format(Locale.US, "%.2f", (track.dsdRate * 44.1) / 1000.0)
                    binding.tvSourceFormatDetails.text = "DSD${track.dsdRate} • $mhz MHz / 1-bit • 2 Channels"
                } else {
                    binding.tvSourceFormatDetails.text = "${track.format} • ${formatKhz(track.sampleRate)} / ${track.bitDepth}-bit • 2 Channels"
                }
            } else {
                binding.tvSourceFormatDetails.text = tr("Tidak aktif", "Inactive")
            }

            // 3. Node 2: Hiresia Engine (Exact Live Processing Telemetry)
            val fileRate = AudioUtilsJNI.AudioServer_getFileSampleRate().let {
                if (it > 0) it else track?.sampleRate ?: 44100
            }
            val devRate = AudioUtilsJNI.AudioServer_getDeviceSampleRate().let {
                if (it > 0) it else fileRate
            }

            val inputSrText = if (track?.isDsd == true) {
                "DSD${track.dsdRate} (${String.format(Locale.US, "%.2f", (track.dsdRate * 44.1) / 1000.0)} MHz)"
            } else {
                formatKhz(fileRate)
            }
            binding.tvEngineInput.text = "Input: $inputSrText"

            binding.tvEngineOutput.text = when {
                isDsdBitstream -> "Output: DSD${track?.dsdRate ?: 64} (${if (outFmtCode == 2) "Native DSD" else "DoP ${formatKhz(devRate)}"})"
                isResampling -> "Output: ${formatKhz(devRate)} (64-Bit 128-Tap Kaiser Sinc)"
                else -> "Output: ${formatKhz(devRate)}"
            }

            binding.tvEngineProcessing.text = when {
                isActuallyBp && outFmtCode == 2 ->
                    "Processing: Bit-Exact 1-Bit Native DSD (Zero DSP)"
                isActuallyBp && outFmtCode == 1 ->
                    "Processing: Bit-Exact DoP v1.1 Stream (Zero DSP)"
                isActuallyBp ->
                    "Processing: Bit-Exact Integer Pass (Zero-Float · 0.0 dB)"
                track?.isDsd == true && !isDsdBitstream ->
                    "Processing: 64-Bit Multi-Stage Byte-LUT DSD→PCM" + if (isDspActive) " + 64-Bit DSP" else ""
                isDspActive && isResampling ->
                    "Processing: 64-Bit Double DSP + 128-Tap Kaiser Sinc"
                isDspActive ->
                    "Processing: 64-Bit Double Precision DSP (Orfanidis / Limiter)"
                isResampling ->
                    "Processing: 64-Bit 128-Tap Polyphase Kaiser Sinc Resampler"
                isDownQuant ->
                    "Processing: 64-Bit TPDF + 3rd-Order Lipshitz Noise Shaping"
                isUsbDirect ->
                    "Processing: 64-Bit Precision Pass → USB Direct"
                else ->
                    "Processing: Flat 0.0 dB Pass → Android AAudio Float"
            }

            val isEngineActive = (track != null || state.isPlaying)
            setNodeActive(binding.layoutNodeEngineCircle, binding.ivNodeEngineIcon, isEngineActive, context)

            // 4. Node 3: EQ (10-Band 64-Bit Parametric EQ)
            val isEqUserEnabled = AudioSettingsRepository.isGraphicEqEnabled
            val hasNonFlatEq = isEqUserEnabled && (
                kotlin.math.abs(AudioSettingsRepository.eqPreampDb) >= 0.02f ||
                AudioSettingsRepository.getAllBandParams().any { b ->
                    b.enabled && (b.type.id == 3 || b.type.id == 4 || kotlin.math.abs(b.gainDb) >= 0.02f)
                }
            )

            when {
                isDsdBitstream -> {
                    binding.tvEqState.text = tr("State: Bypassed (Bitstream DSD murni)", "State: Bypassed (Pure DSD Bitstream)")
                    binding.tvEqConfig.text = "Config: Untouched 1-bit DSD"
                    setNodeActive(binding.layoutNodeEqCircle, binding.ivNodeEqIcon, false, context)
                }
                hasNonFlatEq -> {
                    val presetName = AppLanguageManager.translateString(AudioSettingsRepository.activeEqPresetName)
                    val preampStr = String.format(Locale.US, "%+.1f", AudioSettingsRepository.eqPreampDb)
                    binding.tvEqState.text = "State: Active (10-Band 64-bit Orfanidis PEQ · $presetName)"
                    val ag = if (AudioSettingsRepository.isAutoGainEnabled) tr("AutoGain: Aktif", "AutoGain: On") else tr("AutoGain: Nonaktif", "AutoGain: Off")
                    binding.tvEqConfig.text = "Config: Preamp $preampStr dB · $ag"
                    setNodeActive(binding.layoutNodeEqCircle, binding.ivNodeEqIcon, true, context)
                }
                isEqUserEnabled -> {
                    binding.tvEqState.text = tr("State: Flat 0.0 dB (Auto-Bypassed Bit-Exact)", "State: Flat 0.0 dB (Auto-Bypassed Bit-Exact)")
                    binding.tvEqConfig.text = "Config: All bands 0.0 dB · Zero bit alteration"
                    setNodeActive(binding.layoutNodeEqCircle, binding.ivNodeEqIcon, false, context)
                }
                else -> {
                    binding.tvEqState.text = "State: Disabled (Bypassed)"
                    binding.tvEqConfig.text = "Config: None"
                    setNodeActive(binding.layoutNodeEqCircle, binding.ivNodeEqIcon, false, context)
                }
            }

            // 5. Node 4: Crossfeed (Bauer bs2b)
            val isCrossfeedUserEnabled = AudioSettingsRepository.isCrossfeedEnabled
            when {
                isDsdBitstream -> {
                    binding.tvCrossfeedState.text = tr("State: Bypassed (Bitstream DSD murni)", "State: Bypassed (Pure DSD Bitstream)")
                    setNodeActive(binding.layoutNodeCrossfeedCircle, binding.ivNodeCrossfeedIcon, false, context)
                }
                isCrossfeedUserEnabled -> {
                    binding.tvCrossfeedState.text = "State: Active (64-bit Bauer bs2b · Level ${AudioSettingsRepository.crossfeedLevel})"
                    setNodeActive(binding.layoutNodeCrossfeedCircle, binding.ivNodeCrossfeedIcon, true, context)
                }
                else -> {
                    binding.tvCrossfeedState.text = "State: Disabled (Bypassed)"
                    setNodeActive(binding.layoutNodeCrossfeedCircle, binding.ivNodeCrossfeedIcon, false, context)
                }
            }

            // 6. Node 5: Volume Engine
            val effType = AudioPlayerController.effectiveVolumeType.value

            binding.tvVolumeMode.text = when (effType) {
                EffectiveVolumeType.HARDWARE_DAC -> {
                    val limStr = if (AudioSettingsRepository.isDacSafeLimitEnabled) tr("Maks. 80%", "Max 80%") else tr("Penuh 100% / 0 dB", "Full 100% / 0 dB")
                    "Mode: Hardware DAC Volume (UAC Analog/Chip Mixer · $limStr)"
                }
                EffectiveVolumeType.SOFTWARE -> {
                    val curve = when (AudioSettingsRepository.volumeCurve) {
                        0 -> "Linear"
                        1 -> "Perceptual Cubic"
                        else -> "Logarithmic -96dB"
                    }
                    val dither = if (AudioSettingsRepository.isDitherEnabled) " + 64-bit TPDF" else ""
                    "Mode: Software Volume 64-bit Ramp ($curve$dither)"
                }
                EffectiveVolumeType.INTERNAL_SYSTEM ->
                    "Mode: Android OS System Volume (C++ DSP Unity 0.0 dB)"
                EffectiveVolumeType.BIT_PERFECT_LOCKED ->
                    "Mode: Locked 0.0 dB Unity Gain (No Attenuation)"
            }

            binding.tvVolumeLevel.text = "Level: ${AudioPlayerController.getNowPlayingVolumeLabel()}"
            val isVolActive = (effType != EffectiveVolumeType.BIT_PERFECT_LOCKED)
            setNodeActive(binding.layoutNodeVolumeCircle, binding.ivNodeVolumeIcon, isVolActive, context)

            // 7. Node 6: Signal Output (100% Honest Hardware & OS Driver Telemetry)
            val uacLabel = if (dac?.isUac2 == true) "UAC 2.0" else "UAC 1.0"
            binding.tvOutputDriver.text = when {
                isUsbDirect -> "Output: USB Exclusive Driver ($uacLabel · Bypass Android AudioFlinger)"
                outFmtCode == 5 -> "Output: Android AAudio Exclusive (Direct HAL)"
                isUsbConnected -> "Output: Android USB Audio (OS AudioFlinger Mixer)"
                else -> "Output: Android Audio Output (AAudio Shared · OS AudioFlinger)"
            }

            binding.tvOutputDevice.text = if (isUsbConnected) {
                "Device: USB DAC (${dac?.name ?: "USB DAC"})"
            } else {
                "Device: Internal Phone Audio (Speaker / Headphone)"
            }

            binding.tvOutputRate.text = if (isResampling) {
                "Sampling Rate: ${formatKhz(fileRate)} → ${formatKhz(devRate)}"
            } else {
                "Sampling Rate: ${formatKhz(devRate)}"
            }

            val srcBits = track?.bitDepth ?: 16
            binding.tvOutputBits.text = when {
                isDsdBitstream -> "Bits: 1-bit DSD (${if (outFmtCode == 2) "32-bit USB Slot" else "24-bit DoP Frame"})"
                isUsbDirect && isDownQuant -> {
                    val ditherNote = if (AudioSettingsRepository.isDitherEnabled) "TPDF + Lipshitz" else "Truncated"
                    "Bits: $srcBits-bit → $outBitDepth-bit ($ditherNote)"
                }
                isUsbDirect -> {
                    val slotNote = if (usbSubslot > 0) " (${usbSubslot * 8}-bit USB Slot)" else ""
                    "Bits: $outBitDepth-bit$slotNote"
                }
                outFmtCode == 3 || outFmtCode == 5 -> "Bits: 32-bit Float (24-bit Exact Integer Precision)"
                else -> "Bits: $outBitDepth-bit"
            }

            binding.tvOutputChannels.text = "Channels: 2 (Stereo)"

            binding.tvOutputFormat.text = "Format: " + when (outFmtCode) {
                2 -> "Native DSD (1-bit Raw DSD_U32 Bitstream)"
                1 -> "DoP v1.1 (DSD over 24-bit PCM · Marker 0x05/0xFA)"
                0 -> {
                    val wireFmt = when (usbSubslot) {
                        2 -> "S16_LE"
                        3 -> "S24_3LE"
                        4 -> if (outBitDepth <= 24) "S32_LE (24-bit MSB)" else "S32_LE"
                        else -> "Integer PCM"
                    }
                    if (isActuallyBp) "Bit-Exact Direct Integer PCM ($wireFmt)"
                    else "64-Bit Quantized Integer PCM ($wireFmt)"
                }
                5 -> "AAudio Exclusive 32-bit Float PCM"
                4 -> "AAudio Integer PCM (${outBitDepth}-bit)"
                else -> "AAudio Shared 32-bit Float PCM (via OS Mixer)"
            }

            val isOutputActive = (track != null || state.isPlaying)
            setNodeActive(binding.layoutNodeOutputCircle, binding.ivNodeOutputIcon, isOutputActive, context)
        }

        // Live observation while bottom sheet is open
        dialogScope.launch {
            AudioPlayerController.playbackState.collectLatest { state ->
                updateUi(state)
            }
        }
        dialogScope.launch {
            AudioPlayerController.volumeFraction.collectLatest {
                updateUi(AudioPlayerController.playbackState.value)
            }
        }

        dialog.setOnDismissListener {
            dialogScope.cancel()
        }

        dialog.show()
    }

    private fun setNodeActive(circleLayout: View, iconView: android.widget.ImageView, isActive: Boolean, context: Context) {
        val scheme = AudioSettingsRepository.getCurrentScheme()
        if (isActive) {
            circleLayout.setBackgroundResource(R.drawable.bg_node_circle_active)
            circleLayout.backgroundTintList = ColorStateList.valueOf(scheme.accent)
            iconView.imageTintList = ColorStateList.valueOf(scheme.onAccent)
        } else {
            circleLayout.setBackgroundResource(R.drawable.bg_node_circle_inactive)
            circleLayout.backgroundTintList = ColorStateList.valueOf(scheme.surface2)
            iconView.imageTintList = ColorStateList.valueOf(scheme.muted)
        }
    }
}
