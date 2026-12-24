#include "audio_engine.h"
#include <android/log.h>
#include <android/api-level.h>
#include <sys/resource.h>
#include <sys/prctl.h>
#include <cstdint>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <chrono>
#include <unistd.h>

#define LOG_TAG "AudioEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
// Official Android NDK API 31+ AAudio format enum values (safe to define when compiling with minSdk 26)
constexpr aaudio_format_t HIRESIA_AAUDIO_FORMAT_PCM_I24_PACKED = static_cast<aaudio_format_t>(3);
constexpr aaudio_format_t HIRESIA_AAUDIO_FORMAT_PCM_I32        = static_cast<aaudio_format_t>(4);

const char* aaudioFormatName(aaudio_format_t fmt) {
    switch (static_cast<int>(fmt)) {
        case 1: return "PCM_I16";
        case 2: return "PCM_FLOAT";
        case 3: return "PCM_I24_PACKED";
        case 4: return "PCM_I32";
        default: return "UNKNOWN";
    }
}
} // namespace

AudioEngine& AudioEngine::getInstance() {
    static AudioEngine instance;
    return instance;
}

AudioEngine::AudioEngine() {
    ringBuffer.resize(BUFFER_SIZE, 0);
}

AudioEngine::~AudioEngine() {
    shutdown();
}

bool AudioEngine::initAndRun() {
    if (running.load(std::memory_order_acquire)) return true;

    LOGI("Starting Hiresia Reference Audio Engine RT worker thread...");
    running.store(true, std::memory_order_release);
    workerThread = std::thread(&AudioEngine::audioThreadLoop, this);
    return true;
}

void AudioEngine::shutdown() {
    if (!running.load(std::memory_order_acquire)) return;

    LOGI("Shutting down Audio Engine...");
    running.store(false, std::memory_order_release);
    playing.store(false, std::memory_order_release);

    if (workerThread.joinable()) {
        workerThread.join();
    }

    closeAAudioStream();
    usbDriver.closeDevice();
}

void AudioEngine::configureUsbFormatForActiveTrackLocked() {
    if (!isDsdTrack) {
        effectiveDsdMode = dsdMode;
        usbDriver.setAudioFormat(fileSampleRate, bitDepth, 2, false);
        deviceSampleRate = usbDriver.getSampleRate();
        return;
    }

    int effectiveDsdRate = dsdRate > 0 ? dsdRate : 64;
    int nativeDsdFrameRate = (effectiveDsdRate * 44100) / 32; // DSD64->88.2k, DSD128->176.4k, DSD256->352.8k, DSD512->705.6k
    int dopRate = (effectiveDsdRate * 44100) / 16;            // DSD64->176.4k, DSD128->352.8k, DSD256->705.6k

    if (dsdMode == DsdMode::NATIVE_DSD) {
        if (usbDriver.isNativeDsdSupported() && usbDriver.isSampleRateSupported(nativeDsdFrameRate)) {
            usbDriver.setAudioFormat(nativeDsdFrameRate, 32, 2, true);
            if (usbDriver.isNativeDsdActive() && usbDriver.getSampleRate() == nativeDsdFrameRate) {
                effectiveDsdMode = DsdMode::NATIVE_DSD;
                fileSampleRate = nativeDsdFrameRate;
                deviceSampleRate = nativeDsdFrameRate;
                LOGI("USB Native DSD%d ACTIVE (frame clock=%d Hz, DSD_U32)", effectiveDsdRate, nativeDsdFrameRate);
                return;
            }
        }
        LOGW("USB Native DSD%d unsupported on this DAC; auto-falling back to DoP v1.1...", effectiveDsdRate);
    }

    if (dsdMode == DsdMode::DOP || dsdMode == DsdMode::NATIVE_DSD) {
        if (usbDriver.isSampleRateSupported(dopRate)) {
            usbDriver.setAudioFormat(dopRate, 24, 2, false);
            if (usbDriver.getSampleRate() == dopRate && usbDriver.getSubslotSize() >= 3) {
                effectiveDsdMode = DsdMode::DOP;
                fileSampleRate = dopRate;
                deviceSampleRate = dopRate;
                LOGI("USB DoP v1.1 DSD%d ACTIVE (carrier=%d Hz / 24-bit)", effectiveDsdRate, dopRate);
                return;
            }
        }
        LOGW("USB DoP %d Hz unsupported on this DAC; auto-falling back to 64-bit Multi-Stage DSD->PCM...", dopRate);
    }

    // Fallback or explicit DSD_TO_PCM: studio-grade 64-bit Multi-Stage Byte-LUT DSD->PCM (176.4 kHz)
    effectiveDsdMode = DsdMode::DSD_TO_PCM;
    fileSampleRate = 176400;
    bitDepth = 24;
    usbDriver.setAudioFormat(176400, 24, 2, false);
    deviceSampleRate = usbDriver.getSampleRate();
    LOGI("USB DSD->PCM ACTIVE (source=176400 Hz -> DAC=%d Hz)", deviceSampleRate);
}

bool AudioEngine::preparePlayback(const ESDTrackInfo& track) {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    LOGI("Preparing playback: %s (SampleRate: %d, Channels: %d, BitDepth: %d, DSD: %d / DSD%d)",
         track.path.c_str(), track.format.sampleRate, track.format.channels,
         track.format.bitDepth, track.format.isDsd, track.format.dsdRate);

    stop();

    fileSampleRate = track.format.sampleRate > 0 ? track.format.sampleRate : 44100;
    channels = 2; // Strictly 2-channel stereo pipeline (mono upmixed at decode)
    bitDepth = track.format.bitDepth > 0 ? track.format.bitDepth : 16;
    isDsdTrack = track.format.isDsd;
    dsdRate = track.format.dsdRate;
    totalDurationMs.store(track.durationMs, std::memory_order_release);
    currentPositionMs.store(0, std::memory_order_release);
    playedPositionNs.store(0, std::memory_order_release);
    frameRemainderNs = 0;
    cancelGaplessTransition();

    // Initialize 64-bit DSP & Multi-Stage Resampler
    dsp.init(fileSampleRate, channels);
    dsp.setReplayGainValues(track.replayGainTrack, track.replayGainAlbum, 0.0f);
    resampler.reset();
    aaudioQuantizer.reset();

    if (usbDriver.isConnected() && outputType == OutputType::USB_DIRECT) {
        closeAAudioStream();
        std::lock_guard<std::mutex> uLock(usbRenderMutex);
        configureUsbFormatForActiveTrackLocked();
        dsp.init(fileSampleRate, channels);
    } else {
        closeAAudioStream();
        {
            std::lock_guard<std::mutex> uLock(usbRenderMutex);
            usbDriver.stopStreaming();
        }
        if (isDsdTrack) {
            // Internal phone audio always uses our 64-bit Multi-Stage DSD->PCM (never blast raw DoP to speakers!)
            effectiveDsdMode = DsdMode::DSD_TO_PCM;
            fileSampleRate = 176400;
            bitDepth = 24;
            dsp.init(fileSampleRate, channels);
        } else {
            effectiveDsdMode = dsdMode;
        }
        deviceSampleRate = fileSampleRate;
        setupAAudioStream(deviceSampleRate, channels);
    }

    return true;
}

bool AudioEngine::scheduleGaplessTransition(int64_t nextDurationMs) {
    int64_t remaining = static_cast<int64_t>(getQueuedFrames());
    gaplessNextDurationMs.store(nextDurationMs, std::memory_order_release);
    gaplessBoundaryCrossed.store(false, std::memory_order_release);
    gaplessRemainingFrames.store(remaining, std::memory_order_release);
    LOGI("Scheduled TRUE GAPLESS transition in %lld frames (nextDur=%lld ms)",
         static_cast<long long>(remaining), static_cast<long long>(nextDurationMs));
    return true;
}

void AudioEngine::cancelGaplessTransition() {
    gaplessRemainingFrames.store(-1, std::memory_order_release);
    gaplessNextDurationMs.store(0, std::memory_order_release);
    gaplessBoundaryCrossed.store(false, std::memory_order_release);
}

void AudioEngine::play() {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    LOGI("AudioEngine::play (outputType: %d)", static_cast<int>(outputType));
    if ((!isDsdTrack || effectiveDsdMode == DsdMode::DSD_TO_PCM) && (!bitPerfectEnabled || dsp.hasActiveDsp())) {
        dsp.triggerSoftFadeIn();
    }
    if (outputType == OutputType::USB_DIRECT && usbDriver.isConnected()) {
        closeAAudioStream();
        {
            std::lock_guard<std::mutex> uLock(usbRenderMutex);
            if (!usbDriver.startStreaming() || usbDriver.hasFatalError()) {
                LOGE("AudioEngine::play USB DAC startStreaming failed or fatal USB error");
                usbFatalErrorPending.store(true, std::memory_order_release);
                playing.store(false, std::memory_order_release);
                return;
            }
            int activeUsbRate = usbDriver.getSampleRate();
            if (activeUsbRate > 0 && (!isDsdTrack || effectiveDsdMode == DsdMode::DSD_TO_PCM)) {
                deviceSampleRate = activeUsbRate;
            }
        }
        playing.store(true, std::memory_order_release);
    } else {
        playing.store(true, std::memory_order_release);
        if (!isAAudioStreamHealthyLocked()) {
            setupAAudioStream(fileSampleRate > 0 ? fileSampleRate : 48000, channels > 0 ? channels : 2);
        }
        if (aaudioStream) {
            aaudio_stream_state_t st = AAudioStream_getState(aaudioStream);
            if (st != AAUDIO_STREAM_STATE_STARTED && st != AAUDIO_STREAM_STATE_STARTING) {
                aaudio_result_t r = AAudioStream_requestStart(aaudioStream);
                LOGI("AAudioStream_requestStart result: %d (previous state: %d)", r, st);
                if (r != AAUDIO_OK) {
                    LOGW("AAudioStream_requestStart failed (%d); recreating AAudio stream...", r);
                    if (setupAAudioStream(fileSampleRate > 0 ? fileSampleRate : 48000, channels > 0 ? channels : 2) && aaudioStream) {
                        aaudio_result_t r2 = AAudioStream_requestStart(aaudioStream);
                        LOGI("Recreated AAudioStream_requestStart result: %d", r2);
                    }
                }
            }
        }
    }
}

void AudioEngine::pause() {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    LOGI("AudioEngine::pause");
    playing.store(false, std::memory_order_release);
    if (outputType == OutputType::USB_DIRECT && usbDriver.isConnected()) {
        std::lock_guard<std::mutex> uLock(usbRenderMutex);
        usbDriver.stopStreaming();
    } else if (aaudioStream) {
        aaudio_stream_state_t st = AAudioStream_getState(aaudioStream);
        if (st == AAUDIO_STREAM_STATE_STARTED || st == AAUDIO_STREAM_STATE_STARTING) {
            aaudio_result_t r = AAudioStream_requestPause(aaudioStream);
            LOGI("AAudioStream_requestPause result: %d", r);
        }
    }
}

void AudioEngine::stop() {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    LOGI("AudioEngine::stop");
    playing.store(false, std::memory_order_release);
    currentPositionMs.store(0, std::memory_order_release);
    playedPositionNs.store(0, std::memory_order_release);
    frameRemainderNs = 0;
    cancelGaplessTransition();

    if (outputType == OutputType::USB_DIRECT && usbDriver.isConnected()) {
        std::lock_guard<std::mutex> uLock(usbRenderMutex);
        usbDriver.stopStreaming();
    } else if (aaudioStream) {
        AAudioStream_requestStop(aaudioStream);
    }

    // Safe flush on stopped engine
    pendingFlush.store(false, std::memory_order_release);
    readHead.store(0, std::memory_order_release);
    writeHead.store(0, std::memory_order_release);
}

void AudioEngine::seek(int64_t positionMs) {
    LOGI("AudioEngine::seek to %lld ms", static_cast<long long>(positionMs));
    int64_t dur = totalDurationMs.load(std::memory_order_acquire);
    int64_t clampedMs = (dur > 0) ? std::clamp<int64_t>(positionMs, 0, dur) : std::max<int64_t>(0, positionMs);
    currentPositionMs.store(clampedMs, std::memory_order_release);
    playedPositionNs.store(clampedMs * 1000000LL, std::memory_order_release);
    frameRemainderNs = 0;
    cancelGaplessTransition();

    pendingFlush.store(true, std::memory_order_release);
    if (!playing.load(std::memory_order_acquire)) {
        readHead.store(writeHead.load(std::memory_order_acquire), std::memory_order_release);
        pendingFlush.store(false, std::memory_order_release);
        resampler.reset();
        aaudioQuantizer.reset();
    }
    if ((!isDsdTrack || effectiveDsdMode == DsdMode::DSD_TO_PCM) && (!bitPerfectEnabled || dsp.hasActiveDsp())) {
        dsp.triggerSoftFadeIn();
    }
}

void AudioEngine::flushRingBuffer() {
    cancelGaplessTransition();
    pendingFlush.store(true, std::memory_order_release);
    if (!playing.load(std::memory_order_acquire)) {
        readHead.store(0, std::memory_order_release);
        writeHead.store(0, std::memory_order_release);
        pendingFlush.store(false, std::memory_order_release);
        resampler.reset();
        aaudioQuantizer.reset();
    }
}

void AudioEngine::setOutputType(OutputType type) {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    LOGI("AudioEngine::setOutputType: %d (previous: %d)", static_cast<int>(type), static_cast<int>(outputType));
    outputType = type;
    flushRingBuffer();

    if (outputType == OutputType::USB_DIRECT) {
        dsp.setSoftwareVolume(1.0f);
        closeAAudioStream();
        if (usbDriver.isConnected() && playing.load(std::memory_order_acquire)) {
            std::lock_guard<std::mutex> uLock(usbRenderMutex);
            configureUsbFormatForActiveTrackLocked();
            if (usbDriver.startStreaming()) {
                int activeUsbRate = usbDriver.getSampleRate();
                if (activeUsbRate > 0 && (!isDsdTrack || effectiveDsdMode == DsdMode::DSD_TO_PCM)) {
                    deviceSampleRate = activeUsbRate;
                }
            }
        }
    } else {
        {
            std::lock_guard<std::mutex> uLock(usbRenderMutex);
            usbDriver.stopStreaming();
        }
        setupAAudioStream(fileSampleRate > 0 ? fileSampleRate : deviceSampleRate, channels);
        if (playing.load(std::memory_order_acquire) && aaudioStream) {
            AAudioStream_requestStart(aaudioStream);
        }
    }
}

void AudioEngine::setBitPerfect(bool enable) {
    bitPerfectEnabled = enable;
    LOGI("Bit-Perfect mode: %s", bitPerfectEnabled ? "ENABLED" : "DISABLED");
}

bool AudioEngine::isBitPerfectPossibleForUSBAudio() const {
    if (!usbDriver.isConnected()) return false;
    return usbDriver.isSampleRateSupported(fileSampleRate);
}

bool AudioEngine::isDspProcessingActive() const {
    bool isRawDsd = isDsdTrack && (effectiveDsdMode != DsdMode::DSD_TO_PCM);
    if (isRawDsd) return false;
    return dsp.hasActiveDsp();
}

bool AudioEngine::isResamplingActive() const {
    bool isRawDsd = isDsdTrack && (effectiveDsdMode != DsdMode::DSD_TO_PCM);
    if (isRawDsd) return false;
    return (fileSampleRate > 0 && deviceSampleRate > 0 && fileSampleRate != deviceSampleRate);
}

bool AudioEngine::isDownQuantizing() const {
    bool isRawDsd = isDsdTrack && (effectiveDsdMode != DsdMode::DSD_TO_PCM);
    if (isRawDsd) return false;
    if (outputType == OutputType::USB_DIRECT && usbDriver.isConnected()) {
        int dacBits = usbDriver.getDacBitResolution();
        return (dacBits > 0 && bitDepth > dacBits);
    }
    if (aaudioFormat == AAUDIO_FORMAT_PCM_I16 && bitDepth > 16) {
        return true;
    }
    return false;
}

bool AudioEngine::isActuallyBitPerfect() const {
    // Strict audiophile Bit-Perfect standard:
    // 1. Must bypass Android AudioFlinger via USB Direct Driver (usbdevfs)
    // 2. Bit-Perfect mode must be enabled
    // 3. Either untouched 1-bit DSD (Native DSD / DoP v1.1) OR:
    //    - Zero active DSP (no non-flat EQ, Crossfeed, Balance, Mono, ReplayGain, or Software Volume < 1.0)
    //    - Exact sample rate match (zero resampling)
    //    - Zero bit-depth truncation (DAC bit depth >= source bit depth)
    if (outputType != OutputType::USB_DIRECT || !usbDriver.isConnected()) return false;
    if (!bitPerfectEnabled) return false;

    bool isRawDsd = isDsdTrack && (effectiveDsdMode != DsdMode::DSD_TO_PCM);
    if (isRawDsd) return true;

    if (dsp.hasActiveDsp()) return false;
    if (fileSampleRate <= 0 || deviceSampleRate <= 0 || fileSampleRate != deviceSampleRate) return false;
    int dacBits = usbDriver.getDacBitResolution();
    if (dacBits > 0 && bitDepth > dacBits) return false;
    return true;
}

int AudioEngine::getActualOutputBitDepth() const {
    bool isRawDsd = isDsdTrack && (effectiveDsdMode != DsdMode::DSD_TO_PCM);
    if (outputType == OutputType::USB_DIRECT && usbDriver.isConnected()) {
        if (isRawDsd) return 1;
        int dacBits = usbDriver.getDacBitResolution();
        return (dacBits > 0) ? dacBits : bitDepth;
    }
    switch (static_cast<int>(aaudioFormat)) {
        case 1: return 16; // PCM_I16
        case 3: return 24; // PCM_I24_PACKED
        case 4: return 32; // PCM_I32
        default: return 32; // PCM_FLOAT (32-bit IEEE float, 24-bit exact integer mantissa)
    }
}

int AudioEngine::getActualOutputFormatCode() const {
    // 0 = USB Direct Integer PCM, 1 = USB DoP v1.1, 2 = USB Native DSD,
    // 3 = AAudio Shared PCM_FLOAT, 4 = AAudio Integer PCM, 5 = AAudio Exclusive PCM_FLOAT
    bool isRawDsd = isDsdTrack && (effectiveDsdMode != DsdMode::DSD_TO_PCM);
    if (outputType == OutputType::USB_DIRECT && usbDriver.isConnected()) {
        if (isRawDsd) {
            return (effectiveDsdMode == DsdMode::NATIVE_DSD) ? 2 : 1;
        }
        return 0;
    }
    if (aaudioFormat == AAUDIO_FORMAT_PCM_FLOAT) {
        return aaudioExclusiveActive.load(std::memory_order_acquire) ? 5 : 3;
    }
    return 4;
}

bool AudioEngine::initUSBDevice(int fd, int vid, int pid, const std::string& name,
                                const uint8_t* rawDesc, int rawDescLen) {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    playing.store(false, std::memory_order_release);
    usbFatalErrorPending.store(false, std::memory_order_release);

    closeAAudioStream();
    flushRingBuffer();

    std::lock_guard<std::mutex> uLock(usbRenderMutex);
    bool ok = usbDriver.initDevice(fd, vid, pid, name, rawDesc, rawDescLen);
    if (ok) {
        LOGI("USB DAC Attached! Switching output to Direct USB (Bypassing Android OS)");
        outputType = OutputType::USB_DIRECT;
        dsp.setSoftwareVolume(1.0f);
        usbDriver.setDitherEnabled(ditherEnabled.load(std::memory_order_acquire));
    } else {
        outputType = OutputType::AAUDIO;
        setupAAudioStream(fileSampleRate > 0 ? fileSampleRate : 48000, channels > 0 ? channels : 2);
    }
    return ok;
}

void AudioEngine::usbDeviceWasDetached() {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    LOGI("USB DAC Detached! Stopping streaming, releasing USB interfaces & flushing buffers.");
    playing.store(false, std::memory_order_release);
    usbFatalErrorPending.store(false, std::memory_order_release);
    {
        std::lock_guard<std::mutex> uLock(usbRenderMutex);
        usbDriver.closeDevice(true);
    }
    closeAAudioStream();
    flushRingBuffer();
    outputType = OutputType::AAUDIO;
}

bool AudioEngine::refreshAAudioRoute() {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    if (outputType == OutputType::USB_DIRECT && usbDriver.isConnected()) {
        return true;
    }
    bool wasPlaying = playing.load(std::memory_order_acquire);
    LOGI("Refreshing AAudio output route (wasPlaying=%d, sr=%d, ch=%d)", wasPlaying ? 1 : 0, fileSampleRate, channels);
    closeAAudioStream();
    int targetSr = (fileSampleRate > 0) ? fileSampleRate : 48000;
    int targetCh = (channels > 0) ? channels : 2;
    bool ok = setupAAudioStream(targetSr, targetCh);
    if (ok && wasPlaying && aaudioStream) {
        AAudioStream_requestStart(aaudioStream);
    }
    return ok;
}

void AudioEngine::setHardwareVolume(float vol) {
    usbDriver.setHardwareVolume(vol);
}

bool AudioEngine::isAAudioStreamHealthyLocked() const {
    if (!aaudioStream) return false;
    aaudio_stream_state_t st = AAudioStream_getState(aaudioStream);
    if (st == AAUDIO_STREAM_STATE_DISCONNECTED ||
        st == AAUDIO_STREAM_STATE_CLOSING ||
        st == AAUDIO_STREAM_STATE_CLOSED ||
        st == AAUDIO_STREAM_STATE_UNINITIALIZED) {
        return false;
    }
    return true;
}

bool AudioEngine::setupAAudioStream(int sr, int ch) {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    if (aaudioStream) {
        AAudioStream_requestStop(aaudioStream);
        AAudioStream_close(aaudioStream);
        aaudioStream = nullptr;
        aaudioExclusiveActive.store(false, std::memory_order_release);
    }

    int targetSr = (sr > 0) ? sr : 48000;
    int targetCh = (ch > 0) ? ch : 2;
    int apiLevel = android_get_device_api_level();

    struct OpenCandidate {
        int reqRate;
        aaudio_format_t format;
        aaudio_sharing_mode_t sharing;
        aaudio_performance_mode_t perf;
        bool requireExactRate;
    };

    auto tryOpenCandidate = [&](const OpenCandidate& cand) -> bool {
        AAudioStreamBuilder* builder = nullptr;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
            return false;
        }
        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
#if __ANDROID_API__ >= 28
        AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
        AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
#endif
        AAudioStreamBuilder_setChannelCount(builder, targetCh);
        AAudioStreamBuilder_setFormat(builder, cand.format);
        if (cand.reqRate > 0) {
            AAudioStreamBuilder_setSampleRate(builder, cand.reqRate);
        }
        AAudioStreamBuilder_setSharingMode(builder, cand.sharing);
        AAudioStreamBuilder_setPerformanceMode(builder, cand.perf);

        // Request >= 200 ms buffer capacity BEFORE openStream so AudioFlinger MIXER threads
        // (whose threadloop latency can reach 55-85 ms on OEM HALs) never starve on a tiny 2-burst FIFO!
        int32_t estRate = (cand.reqRate > 0) ? cand.reqRate : 48000;
        int32_t reqCap = std::max<int32_t>(8192, (estRate * 200) / 1000);
        AAudioStreamBuilder_setBufferCapacityInFrames(builder, reqCap);

        AAudioStream* stream = nullptr;
        aaudio_result_t openRes = AAudioStreamBuilder_openStream(builder, &stream);
        AAudioStreamBuilder_delete(builder);
        if (openRes != AAUDIO_OK || !stream) {
            return false;
        }

        int actualRate = AAudioStream_getSampleRate(stream);
        if (cand.requireExactRate && cand.reqRate > 0 && actualRate != cand.reqRate) {
            // Reject silent 48 kHz downgrade when probing native rate
            AAudioStream_close(stream);
            return false;
        }

        aaudioStream = stream;
        aaudioFormat = AAudioStream_getFormat(stream);
        aaudioExclusiveActive.store(
            AAudioStream_getSharingMode(stream) == AAUDIO_SHARING_MODE_EXCLUSIVE,
            std::memory_order_release
        );
        if (actualRate > 0) {
            deviceSampleRate = actualRate;
        }
        aaudioQuantizer.setSampleRate(deviceSampleRate);

        // Configure generous active buffer (~120 ms or >= 4 bursts) for zero-XRun playback
        // even across high-latency OEM MIXER threads, screen-off CPU scaling, or UI scrolling.
        int32_t burst = AAudioStream_getFramesPerBurst(stream);
        int32_t cap = AAudioStream_getBufferCapacityInFrames(stream);
        if (cap > 0) {
            int32_t minSafe = std::max<int32_t>(burst > 0 ? burst * 4 : 4096, (deviceSampleRate * 120) / 1000);
            int32_t desired = std::min(cap, minSafe);
            AAudioStream_setBufferSizeInFrames(stream, desired);
        }

        LOGI("AAudio stream opened: rate=%d Hz (req=%d), fmt=%s, sharing=%d, perf=%d, burst=%d, buf=%d/%d (API %d)",
             deviceSampleRate, cand.reqRate, aaudioFormatName(aaudioFormat),
             static_cast<int>(AAudioStream_getSharingMode(stream)),
             static_cast<int>(AAudioStream_getPerformanceMode(stream)),
             burst, AAudioStream_getBufferSizeInFrames(stream), cap, apiLevel);
        return true;
    };

    std::vector<OpenCandidate> plan;

    // PCM_FLOAT has exact 24-bit integer precision (144.5 dB DR), matches Android AudioFlinger &
    // OEM effect chains natively, and avoids OEM MediaTek/Unisoc PCM_I32/MMAP_NOIRQ blocking-write
    // crackling bugs. Use SHARED + PERFORMANCE_MODE_NONE with 200 ms capacity / 120 ms buffer first.
    if (outputType == OutputType::ANDROID_HIRES) {
        plan.push_back({targetSr, AAUDIO_FORMAT_PCM_FLOAT, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_NONE, true});
    }

    // Standard / fallback candidates (allow device-native rate with our 64-bit 128-tap Sinc Resampler!)
    plan.push_back({targetSr, AAUDIO_FORMAT_PCM_FLOAT, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_NONE, false});
    plan.push_back({AAUDIO_UNSPECIFIED, AAUDIO_FORMAT_PCM_FLOAT, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_NONE, false});
    plan.push_back({AAUDIO_UNSPECIFIED, AAUDIO_FORMAT_PCM_I16, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_NONE, false});

    for (const auto& cand : plan) {
        if (tryOpenCandidate(cand)) {
            return true;
        }
    }

    LOGE("Failed to open AAudio stream across all %zu Hi-Res/fallback candidates", plan.size());
    aaudioStream = nullptr;
    return false;
}

void AudioEngine::closeAAudioStream() {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    if (aaudioStream) {
        AAudioStream_requestStop(aaudioStream);
        AAudioStream_close(aaudioStream);
        aaudioStream = nullptr;
        aaudioExclusiveActive.store(false, std::memory_order_release);
    }
}

bool AudioEngine::updateAudioFormat(int sampleRate, int newBitDepth, int newChannels) {
    std::lock_guard<std::recursive_mutex> lock(aaudioMutex);
    if (sampleRate <= 0) return false;
    const int effectiveChannels = 2;
    LOGI("AudioEngine::updateAudioFormat: %d Hz (was %d Hz), %d-bit (was %d), %d ch (src %d ch)",
         sampleRate, fileSampleRate, newBitDepth, bitDepth, effectiveChannels, newChannels);

    if (fileSampleRate == sampleRate && (newBitDepth <= 0 || bitDepth == newBitDepth) &&
        channels == effectiveChannels) {
        return true;
    }

    if (outputType == OutputType::USB_DIRECT && usbDriver.isConnected()) {
        bool wasPlaying = playing.load(std::memory_order_acquire);
        playing.store(false, std::memory_order_release);
        std::lock_guard<std::mutex> uLock(usbRenderMutex);

        fileSampleRate = sampleRate;
        if (newBitDepth > 0) bitDepth = newBitDepth;
        channels = effectiveChannels;
        dsp.init(fileSampleRate, channels);
        resampler.reset();

        usbDriver.stopStreaming();
        configureUsbFormatForActiveTrackLocked();
        dsp.init(fileSampleRate, channels);

        readHead.store(0, std::memory_order_release);
        writeHead.store(0, std::memory_order_release);
        pendingFlush.store(false, std::memory_order_release);

        usleep(15000);
        if (wasPlaying) {
            if (usbDriver.startStreaming()) {
                int activeUsbRate = usbDriver.getSampleRate();
                if (activeUsbRate > 0 && (!isDsdTrack || effectiveDsdMode == DsdMode::DSD_TO_PCM)) {
                    deviceSampleRate = activeUsbRate;
                }
                playing.store(true, std::memory_order_release);
            }
        }
    } else {
        fileSampleRate = sampleRate;
        if (newBitDepth > 0) bitDepth = newBitDepth;
        channels = effectiveChannels;
        dsp.init(fileSampleRate, channels);
        resampler.reset();
        if (outputType == OutputType::AAUDIO || outputType == OutputType::ANDROID_HIRES) {
            setupAAudioStream(fileSampleRate, channels);
            if (playing.load(std::memory_order_acquire) && aaudioStream) {
                AAudioStream_requestStart(aaudioStream);
            }
        }
    }
    return true;
}

void AudioEngine::queuePcmInt32(const int32_t* pcm, int numFrames) {
    if (!pcm || numFrames <= 0) return;

    // Wait-free SPSC producer: only mutates writeHead (never races with consumer's readHead!)
    size_t wh = writeHead.load(std::memory_order_relaxed);
    size_t rh = readHead.load(std::memory_order_acquire);
    size_t used = (wh - rh) & BUFFER_MASK;
    size_t freeSamples = (BUFFER_SIZE - 2) - used;
    size_t samplesWanted = static_cast<size_t>(numFrames) * 2;
    size_t toWrite = std::min(samplesWanted, freeSamples) & ~1ULL;
    if (toWrite == 0) return;

    size_t firstPart = std::min(toWrite, BUFFER_SIZE - wh);
    std::memcpy(ringBuffer.data() + wh, pcm, firstPart * sizeof(int32_t));
    if (toWrite > firstPart) {
        std::memcpy(ringBuffer.data(), pcm + firstPart, (toWrite - firstPart) * sizeof(int32_t));
    }

    writeHead.store((wh + toWrite) & BUFFER_MASK, std::memory_order_release);
}

void AudioEngine::queuePcmData(const float* pcm, int numFrames) {
    if (!pcm || numFrames <= 0) return;

    size_t wh = writeHead.load(std::memory_order_relaxed);
    size_t rh = readHead.load(std::memory_order_acquire);
    size_t used = (wh - rh) & BUFFER_MASK;
    size_t freeSamples = (BUFFER_SIZE - 2) - used;
    size_t samplesWanted = static_cast<size_t>(numFrames) * 2;
    size_t toWrite = std::min(samplesWanted, freeSamples) & ~1ULL;
    if (toWrite == 0) return;

    for (size_t i = 0; i < toWrite; ++i) {
        double v = std::clamp(static_cast<double>(pcm[i]), -1.0, 1.0);
        ringBuffer[(wh + i) & BUFFER_MASK] = static_cast<int32_t>(std::llround(v * 2147483647.0));
    }
    writeHead.store((wh + toWrite) & BUFFER_MASK, std::memory_order_release);
}

int AudioEngine::readAndQueueNativeFrames(int maxFrames) {
    if (maxFrames <= 0 || !nativeDecoder.isOpen()) return 0;
    size_t samplesNeeded = static_cast<size_t>(maxFrames) * 2;
    if (nativeReadBuffer.size() < samplesNeeded) {
        nativeReadBuffer.resize(samplesNeeded);
    }
    int framesRead = nativeDecoder.readFramesInt32(nativeReadBuffer.data(), maxFrames, effectiveDsdMode);
    if (framesRead > 0) {
        queuePcmInt32(nativeReadBuffer.data(), framesRead);
    }
    return framesRead;
}

int AudioEngine::getQueuedFrames() const {
    size_t wh = writeHead.load(std::memory_order_acquire);
    size_t rh = readHead.load(std::memory_order_acquire);
    size_t samples = (wh - rh) & BUFFER_MASK;
    return static_cast<int>(samples / 2);
}

int AudioEngine::renderAudioBlockInt32(int32_t* outBuffer, int maxFrames) {
    size_t samplesNeeded = static_cast<size_t>(maxFrames) * 2;

    if (pendingFlush.exchange(false, std::memory_order_acq_rel)) {
        size_t whFlush = writeHead.load(std::memory_order_acquire);
        readHead.store(whFlush, std::memory_order_release);
        resampler.reset();
        aaudioQuantizer.reset();
        return 0;
    }

    size_t rh = readHead.load(std::memory_order_relaxed);
    size_t wh = writeHead.load(std::memory_order_acquire);
    size_t available = ((wh - rh) & BUFFER_MASK) & ~1ULL;

    if (available == 0) {
        return 0;
    }

    size_t samplesToCopy = std::min(available, samplesNeeded);
    size_t firstPart = std::min(samplesToCopy, BUFFER_SIZE - rh);
    std::memcpy(outBuffer, ringBuffer.data() + rh, firstPart * sizeof(int32_t));
    if (samplesToCopy > firstPart) {
        std::memcpy(outBuffer + firstPart, ringBuffer.data(), (samplesToCopy - firstPart) * sizeof(int32_t));
    }
    readHead.store((rh + samplesToCopy) & BUFFER_MASK, std::memory_order_release);

    // Never zero-pad partial blocks mid-stream! Return exact rendered frame count so there are zero silence clicks.
    return static_cast<int>(samplesToCopy / 2);
}

aaudio_result_t AudioEngine::writeAllToAAudioLocked(const void* data, int numFrames, int frameBytes, int64_t timeoutNs) {
    if (!aaudioStream || !data || numFrames <= 0 || frameBytes <= 0) return AAUDIO_ERROR_INVALID_STATE;
    const uint8_t* ptr = reinterpret_cast<const uint8_t*>(data);
    int remaining = numFrames;
    int zeroReturns = 0;

    while (remaining > 0 && running.load(std::memory_order_acquire) && playing.load(std::memory_order_acquire)) {
        aaudio_result_t res = AAudioStream_write(aaudioStream, ptr, remaining, timeoutNs);
        if (res < 0) {
            return res;
        }
        if (res == 0) {
            if (++zeroReturns >= 3) {
                LOGW("AAudioStream_write timed out 3x (%d/%d frames remaining, state=%d, xruns=%d)",
                     remaining, numFrames,
                     static_cast<int>(AAudioStream_getState(aaudioStream)),
                     AAudioStream_getXRunCount(aaudioStream));
                return AAUDIO_ERROR_TIMEOUT;
            }
            continue;
        }
        zeroReturns = 0;
        ptr += static_cast<size_t>(res) * static_cast<size_t>(frameBytes);
        remaining -= res;
    }
    return numFrames - remaining;
}

aaudio_result_t AudioEngine::writeInt32ToAAudioLocked(const int32_t* pcm, int numFrames, int64_t timeoutNs) {
    if (!aaudioStream || numFrames <= 0) return AAUDIO_ERROR_INVALID_STATE;
    const size_t totalSamples = static_cast<size_t>(numFrames) * 2;

    if (aaudioFormat == HIRESIA_AAUDIO_FORMAT_PCM_I32) {
        return writeAllToAAudioLocked(pcm, numFrames, 2 * sizeof(int32_t), timeoutNs);
    } else if (aaudioFormat == HIRESIA_AAUDIO_FORMAT_PCM_I24_PACKED) {
        if (aaudioI24Scratch.size() < totalSamples * 3) {
            aaudioI24Scratch.resize(totalSamples * 3);
        }
        uint8_t* dst = aaudioI24Scratch.data();
        for (size_t i = 0; i < totalSamples; ++i) {
            uint32_t u = static_cast<uint32_t>(pcm[i]);
            dst[i * 3 + 0] = static_cast<uint8_t>((u >> 8) & 0xFF);
            dst[i * 3 + 1] = static_cast<uint8_t>((u >> 16) & 0xFF);
            dst[i * 3 + 2] = static_cast<uint8_t>((u >> 24) & 0xFF);
        }
        return writeAllToAAudioLocked(dst, numFrames, 2 * 3, timeoutNs);
    } else if (aaudioFormat == AAUDIO_FORMAT_PCM_I16) {
        if (aaudioI16Scratch.size() < totalSamples) {
            aaudioI16Scratch.resize(totalSamples);
        }
        bool needsDither = (bitDepth > 16) && ditherEnabled.load(std::memory_order_acquire);
        if (needsDither) {
            for (size_t i = 0; i < totalSamples; ++i) {
                aaudioI16Scratch[i] = aaudioQuantizer.quantizeInt32To16(pcm[i], static_cast<int>(i & 1), true);
            }
        } else {
            for (size_t i = 0; i < totalSamples; ++i) {
                aaudioI16Scratch[i] = static_cast<int16_t>(pcm[i] >> 16);
            }
        }
        return writeAllToAAudioLocked(aaudioI16Scratch.data(), numFrames, 2 * sizeof(int16_t), timeoutNs);
    } else {
        if (aaudioFloatScratch.size() < totalSamples) {
            aaudioFloatScratch.resize(totalSamples);
        }
        constexpr double INV_INT32_MAX = 1.0 / 2147483648.0;
        for (size_t i = 0; i < totalSamples; ++i) {
            aaudioFloatScratch[i] = static_cast<float>(static_cast<double>(pcm[i]) * INV_INT32_MAX);
        }
        return writeAllToAAudioLocked(aaudioFloatScratch.data(), numFrames, 2 * sizeof(float), timeoutNs);
    }
}

aaudio_result_t AudioEngine::writeDoubleToAAudioLocked(const double* pcm, int numFrames, int64_t timeoutNs) {
    if (!aaudioStream || numFrames <= 0) return AAUDIO_ERROR_INVALID_STATE;
    const size_t totalSamples = static_cast<size_t>(numFrames) * 2;
    const bool useDither = ditherEnabled.load(std::memory_order_acquire);

    if (aaudioFormat == HIRESIA_AAUDIO_FORMAT_PCM_I32) {
        if (aaudioI32Scratch.size() < totalSamples) {
            aaudioI32Scratch.resize(totalSamples);
        }
        for (size_t i = 0; i < totalSamples; ++i) {
            aaudioI32Scratch[i] = aaudioQuantizer.quantize32(pcm[i]);
        }
        return writeAllToAAudioLocked(aaudioI32Scratch.data(), numFrames, 2 * sizeof(int32_t), timeoutNs);
    } else if (aaudioFormat == HIRESIA_AAUDIO_FORMAT_PCM_I24_PACKED) {
        if (aaudioI24Scratch.size() < totalSamples * 3) {
            aaudioI24Scratch.resize(totalSamples * 3);
        }
        uint8_t* dst = aaudioI24Scratch.data();
        for (size_t i = 0; i < totalSamples; ++i) {
            int32_t v = aaudioQuantizer.quantize24(pcm[i], static_cast<int>(i & 1), useDither);
            dst[i * 3 + 0] = static_cast<uint8_t>(v & 0xFF);
            dst[i * 3 + 1] = static_cast<uint8_t>((v >> 8) & 0xFF);
            dst[i * 3 + 2] = static_cast<uint8_t>((v >> 16) & 0xFF);
        }
        return writeAllToAAudioLocked(dst, numFrames, 2 * 3, timeoutNs);
    } else if (aaudioFormat == AAUDIO_FORMAT_PCM_I16) {
        if (aaudioI16Scratch.size() < totalSamples) {
            aaudioI16Scratch.resize(totalSamples);
        }
        for (size_t i = 0; i < totalSamples; ++i) {
            aaudioI16Scratch[i] = aaudioQuantizer.quantize16(pcm[i], static_cast<int>(i & 1), useDither, true);
        }
        return writeAllToAAudioLocked(aaudioI16Scratch.data(), numFrames, 2 * sizeof(int16_t), timeoutNs);
    } else {
        if (aaudioFloatScratch.size() < totalSamples) {
            aaudioFloatScratch.resize(totalSamples);
        }
        for (size_t i = 0; i < totalSamples; ++i) {
            aaudioFloatScratch[i] = static_cast<float>(std::clamp(pcm[i], -1.0, 1.0));
        }
        return writeAllToAAudioLocked(aaudioFloatScratch.data(), numFrames, 2 * sizeof(float), timeoutNs);
    }
}

void AudioEngine::audioThreadLoop() {
    // Elevate audio worker thread to Android ANDROID_PRIORITY_URGENT_AUDIO (-19) for glitch-free scheduling
    prctl(PR_SET_NAME, "HiresiaAudioRT", 0, 0, 0);
    if (setpriority(PRIO_PROCESS, 0, -19) != 0) {
        setpriority(PRIO_PROCESS, 0, -16);
    }
    LOGI("Hiresia RT Audio worker thread started (nice=%d).", getpriority(PRIO_PROCESS, 0));

    constexpr int BLOCK_FRAMES = 512;
    std::vector<int32_t> intBlock(BLOCK_FRAMES * 2, 0);
    std::vector<double> doubleBlock(BLOCK_FRAMES * 2, 0.0);
    std::vector<double> resampleDoubleBlock;
    constexpr double INV_INT32_MAX = 1.0 / 2147483648.0;

    while (running.load(std::memory_order_acquire)) {
        if (!playing.load(std::memory_order_acquire)) {
            vuLevels.peakLeft = 0.0f;
            vuLevels.peakRight = 0.0f;
            std::this_thread::sleep_for(std::chrono::milliseconds(15));
            continue;
        }

        int framesRendered = renderAudioBlockInt32(intBlock.data(), BLOCK_FRAMES);
        if (framesRendered <= 0) {
            // Never inject abrupt 512-frame hard-zero silence blocks on transient decoder jitter!
            // The USB DAC hardware URB ring (12-48 ms) absorbs brief 1-2 ms pauses cleanly.
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
            continue;
        }

        bool isRawDsd = isDsdTrack && effectiveDsdMode != DsdMode::DSD_TO_PCM;
        bool shouldProcessDsp = !isRawDsd && (!bitPerfectEnabled || dsp.hasActiveDsp());
        bool isUsbDirect = (outputType == OutputType::USB_DIRECT && usbDriver.isConnected());
        bool writeSucceeded = true;

        // TRUE BIT-PERFECT ZERO-FLOAT INTEGER FAST PATH (for BOTH USB DAC AND Internal Integer AAudio!):
        bool canUseZeroFloatInt32 =
            (isUsbDirect && (isRawDsd || (!shouldProcessDsp && fileSampleRate == deviceSampleRate))) ||
            (!isUsbDirect && !shouldProcessDsp && fileSampleRate == deviceSampleRate && aaudioFormat != AAUDIO_FORMAT_PCM_FLOAT);

        if (canUseZeroFloatInt32) {
            // Read-only VU metering (touches ZERO audio bits!)
            float maxL = 0.0f, maxR = 0.0f;
            if (!isRawDsd) {
                for (int i = 0; i < framesRendered; ++i) {
                    float absL = static_cast<float>(std::abs(static_cast<double>(intBlock[i * 2])) * INV_INT32_MAX);
                    float absR = static_cast<float>(std::abs(static_cast<double>(intBlock[i * 2 + 1])) * INV_INT32_MAX);
                    if (absL > maxL) maxL = absL;
                    if (absR > maxR) maxR = absR;
                }
            } else {
                maxL = 0.45f;
                maxR = 0.45f;
            }
            vuLevels.peakLeft = std::max(maxL, vuLevels.peakLeft * 0.88f);
            vuLevels.peakRight = std::max(maxR, vuLevels.peakRight * 0.88f);

            if (isUsbDirect) {
                std::lock_guard<std::mutex> uLock(usbRenderMutex);
                if (!playing.load(std::memory_order_acquire) || outputType != OutputType::USB_DIRECT || !usbDriver.isConnected()) {
                    continue;
                }
                if (!usbDriver.isStreamingActive()) {
                    if (!usbDriver.startStreaming()) {
                        usbFatalErrorPending.store(true, std::memory_order_release);
                        playing.store(false, std::memory_order_release);
                        writeSucceeded = false;
                    } else {
                        int activeUsbRate = usbDriver.getSampleRate();
                        if (activeUsbRate > 0 && !isRawDsd) {
                            deviceSampleRate = activeUsbRate;
                        }
                    }
                }
                if (writeSucceeded) {
                    if (!isRawDsd && fileSampleRate != deviceSampleRate) {
                        for (int i = 0; i < framesRendered * 2; ++i) {
                            doubleBlock[i] = static_cast<double>(intBlock[i]) * INV_INT32_MAX;
                        }
                        resampler.configure(fileSampleRate, deviceSampleRate);
                        int outFrames = resampler.processInterleavedDouble(doubleBlock.data(), framesRendered, resampleDoubleBlock);
                        if (outFrames > 0) {
                            usbDriver.writeDoubleFramesBitPerfect(resampleDoubleBlock.data(), outFrames);
                        }
                    } else {
                        usbDriver.writeInt32FramesBitPerfect(intBlock.data(), framesRendered, bitDepth);
                    }
                    if (usbDriver.hasFatalError() || !usbDriver.isStreamingActive()) {
                        LOGW("USB Direct zero-float path encountered fatal error, flagging recovery");
                        usbFatalErrorPending.store(true, std::memory_order_release);
                        playing.store(false, std::memory_order_release);
                        writeSucceeded = false;
                    }
                }
            } else {
                bool needSleepRecovery = false;
                {
                    std::unique_lock<std::recursive_mutex> lock(aaudioMutex);
                    if (playing.load(std::memory_order_acquire) && !isAAudioStreamHealthyLocked()) {
                        if (setupAAudioStream(fileSampleRate > 0 ? fileSampleRate : 48000, channels > 0 ? channels : 2) && aaudioStream) {
                            AAudioStream_requestStart(aaudioStream);
                        }
                    }
                    if (aaudioStream && playing.load(std::memory_order_acquire)) {
                        aaudio_result_t writeRes = writeInt32ToAAudioLocked(intBlock.data(), framesRendered, 100 * 1000000LL);
                        if (writeRes < 0) {
                            LOGW("AAudio zero-float write failed (res=%d: %s), rebuilding stream",
                                 writeRes, AAudio_convertResultToText(writeRes));
                            writeSucceeded = false;
                            closeAAudioStream();
                            needSleepRecovery = true;
                        }
                    } else {
                        writeSucceeded = false;
                    }
                }
                if (needSleepRecovery) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(60));
                    std::unique_lock<std::recursive_mutex> lock(aaudioMutex);
                    if (playing.load(std::memory_order_acquire) && !(outputType == OutputType::USB_DIRECT && usbDriver.isConnected())) {
                        if (setupAAudioStream(fileSampleRate > 0 ? fileSampleRate : 48000, channels > 0 ? channels : 2) && aaudioStream) {
                            AAudioStream_requestStart(aaudioStream);
                        }
                    }
                }
            }
        } else {
            // REFERENCE END-TO-END 64-BIT DOUBLE PRECISION PATH:
            // int32_t -> double64 -> 64-bit Orfanidis EQ/Crossfeed/Limiter -> 64-bit Multi-Stage Sinc Resampler
            // -> 64-bit Psychoacoustic Noise-Shaped Quantizer -> DAC / AAudio! (ZERO float32 bottleneck!)
            for (int i = 0; i < framesRendered * 2; ++i) {
                doubleBlock[i] = static_cast<double>(intBlock[i]) * INV_INT32_MAX;
            }

            if (shouldProcessDsp) {
                dsp.processInterleavedDouble(doubleBlock.data(), framesRendered);
            }

            float maxL = 0.0f, maxR = 0.0f;
            for (int i = 0; i < framesRendered; ++i) {
                float absL = static_cast<float>(std::abs(doubleBlock[i * 2]));
                float absR = static_cast<float>(std::abs(doubleBlock[i * 2 + 1]));
                if (absL > maxL) maxL = absL;
                if (absR > maxR) maxR = absR;
            }
            vuLevels.peakLeft = std::max(maxL, vuLevels.peakLeft * 0.88f);
            vuLevels.peakRight = std::max(maxR, vuLevels.peakRight * 0.88f);

            if (isUsbDirect) {
                std::lock_guard<std::mutex> uLock(usbRenderMutex);
                if (!playing.load(std::memory_order_acquire) || outputType != OutputType::USB_DIRECT || !usbDriver.isConnected()) {
                    continue;
                }
                if (!usbDriver.isStreamingActive()) {
                    if (!usbDriver.startStreaming()) {
                        usbFatalErrorPending.store(true, std::memory_order_release);
                        playing.store(false, std::memory_order_release);
                        writeSucceeded = false;
                    } else {
                        int activeUsbRate = usbDriver.getSampleRate();
                        if (activeUsbRate > 0 && !isRawDsd) {
                            deviceSampleRate = activeUsbRate;
                        }
                    }
                }
                if (writeSucceeded) {
                    if (fileSampleRate == deviceSampleRate) {
                        usbDriver.writeDoubleFramesBitPerfect(doubleBlock.data(), framesRendered);
                    } else {
                        resampler.configure(fileSampleRate, deviceSampleRate);
                        int outFrames = resampler.processInterleavedDouble(doubleBlock.data(), framesRendered, resampleDoubleBlock);
                        if (outFrames > 0) {
                            usbDriver.writeDoubleFramesBitPerfect(resampleDoubleBlock.data(), outFrames);
                        }
                    }
                    if (usbDriver.hasFatalError() || !usbDriver.isStreamingActive()) {
                        LOGW("USB Direct 64-bit path encountered fatal error, flagging recovery");
                        usbFatalErrorPending.store(true, std::memory_order_release);
                        playing.store(false, std::memory_order_release);
                        writeSucceeded = false;
                    }
                }
            } else {
                bool needSleepRecovery = false;
                {
                    std::unique_lock<std::recursive_mutex> lock(aaudioMutex);
                    if (playing.load(std::memory_order_acquire) && !isAAudioStreamHealthyLocked()) {
                        LOGW("AAudio stream unhealthy/disconnected before write, reopening...");
                        if (setupAAudioStream(fileSampleRate > 0 ? fileSampleRate : 48000, channels > 0 ? channels : 2) && aaudioStream) {
                            AAudioStream_requestStart(aaudioStream);
                        }
                    }
                    if (aaudioStream && playing.load(std::memory_order_acquire)) {
                        int64_t timeoutNs = 100 * 1000000LL;
                        aaudio_result_t writeRes = 0;
                        if (deviceSampleRate == fileSampleRate) {
                            writeRes = writeDoubleToAAudioLocked(doubleBlock.data(), framesRendered, timeoutNs);
                        } else {
                            resampler.configure(fileSampleRate, deviceSampleRate);
                            int outFrames = resampler.processInterleavedDouble(doubleBlock.data(), framesRendered, resampleDoubleBlock);
                            if (outFrames > 0) {
                                writeRes = writeDoubleToAAudioLocked(resampleDoubleBlock.data(), outFrames, timeoutNs);
                            }
                        }
                        if (writeRes < 0) {
                            LOGW("AAudioStream_write failed (res=%d: %s), closing stale stream for auto-rebuild",
                                 writeRes, AAudio_convertResultToText(writeRes));
                            writeSucceeded = false;
                            closeAAudioStream();
                            needSleepRecovery = true;
                        }
                    } else {
                        writeSucceeded = false;
                    }
                }
                if (needSleepRecovery) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(60));
                    std::unique_lock<std::recursive_mutex> lock(aaudioMutex);
                    if (playing.load(std::memory_order_acquire) && !(outputType == OutputType::USB_DIRECT && usbDriver.isConnected())) {
                        if (setupAAudioStream(fileSampleRate > 0 ? fileSampleRate : 48000, channels > 0 ? channels : 2) && aaudioStream) {
                            aaudio_result_t r = AAudioStream_requestStart(aaudioStream);
                            LOGI("AAudio stream rebuilt after route change (start res=%d)", r);
                        }
                    }
                }
            }
        }

        // Sample-accurate nanosecond playback clock (zero integer-ms truncation drift!) + Gapless boundary tracking
        if (writeSucceeded) {
            int64_t gapRem = gaplessRemainingFrames.load(std::memory_order_acquire);
            if (gapRem >= 0) {
                gapRem -= framesRendered;
                if (gapRem <= 0) {
                    gaplessRemainingFrames.store(-1, std::memory_order_release);
                    int64_t nextDur = gaplessNextDurationMs.load(std::memory_order_acquire);
                    if (nextDur > 0) {
                        totalDurationMs.store(nextDur, std::memory_order_release);
                    }
                    playedPositionNs.store(0, std::memory_order_release);
                    frameRemainderNs = 0;
                    currentPositionMs.store(0, std::memory_order_release);
                    gaplessBoundaryCrossed.store(true, std::memory_order_release);
                    LOGI("TRUE GAPLESS track boundary crossed cleanly!");
                } else {
                    gaplessRemainingFrames.store(gapRem, std::memory_order_release);
                }
            }

            int64_t effectiveRate = (fileSampleRate > 0) ? fileSampleRate : 44100;
            int64_t totalNum = static_cast<int64_t>(framesRendered) * 1000000000LL + frameRemainderNs;
            int64_t addedNs = totalNum / effectiveRate;
            frameRemainderNs = totalNum % effectiveRate;

            int64_t newNs = playedPositionNs.load(std::memory_order_relaxed) + addedNs;
            int64_t newMs = newNs / 1000000LL;
            int64_t dur = totalDurationMs.load(std::memory_order_acquire);
            if (dur > 0 && newMs > dur) {
                newMs = dur;
                newNs = dur * 1000000LL;
            }
            playedPositionNs.store(newNs, std::memory_order_release);
            currentPositionMs.store(newMs, std::memory_order_release);
        }
    }

    LOGI("Audio worker thread exited.");
}
