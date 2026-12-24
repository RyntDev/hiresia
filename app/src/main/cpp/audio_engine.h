#pragma once

#include <cstdint>
#include "audio_types.h"
#include "dsp_processor.h"
#include "usb_audio_driver.h"
#include "dsd_decoder.h"
#include "sinc_resampler.h"
#include "native_decoder.h"
#include "quantizer.h"
#include <aaudio/AAudio.h>
#include <thread>
#include <atomic>
#include <mutex>
#include <vector>
#include <string>

class AudioEngine {
public:
    static AudioEngine& getInstance();

    bool initAndRun();
    void shutdown();

    // Track Preparation & Playback Control
    bool preparePlayback(const ESDTrackInfo& trackInfo);
    void play();
    void pause();
    void stop();
    void seek(int64_t positionMs);
    void flushRingBuffer();

    // True Sample-Accurate Gapless Transition
    bool scheduleGaplessTransition(int64_t nextDurationMs);
    void cancelGaplessTransition();
    bool consumeGaplessTransitionCompleted() { return gaplessBoundaryCrossed.exchange(false, std::memory_order_acq_rel); }

    bool isPlaying() const { return playing.load(std::memory_order_acquire); }
    int64_t getCurrentPositionMs() const { return currentPositionMs.load(std::memory_order_acquire); }
    int64_t getTotalDurationMs() const { return totalDurationMs.load(std::memory_order_acquire); }
    void updateDurationMs(int64_t durationMs) { if (durationMs > 0) totalDurationMs.store(durationMs, std::memory_order_release); }

    // Output Device & Bit-Perfect Configuration
    void setOutputType(OutputType type);
    OutputType getOutputType() const { return outputType; }
    void setBitPerfect(bool enable);
    bool isBitPerfect() const { return bitPerfectEnabled; }
    bool isBitPerfectPossibleForUSBAudio() const;

    // USB Audio Device Management
    bool initUSBDevice(int fd, int vid, int pid, const std::string& name,
                       const uint8_t* rawDesc = nullptr, int rawDescLen = 0);
    void usbDeviceWasDetached();
    bool consumeFatalUsbError() { return usbFatalErrorPending.exchange(false, std::memory_order_acq_rel); }
    bool refreshAAudioRoute();
    bool isUSBConnected() const { return usbDriver.isConnected(); }
    bool isUSBUAC2() const { return usbDriver.isUAC2(); }
    bool isUSBNativeDsdSupported() const { return usbDriver.isNativeDsdSupported(); }
    bool isUSBNativeDsdActive() const { return usbDriver.isNativeDsdActive(); }
    std::string getUSBDeviceName() const { return usbDriver.getDeviceName(); }
    std::vector<int> getUSBSupportedSampleRates() const { return usbDriver.getSupportedSampleRates(); }
    void setBlockUsbHid(bool enable) { usbDriver.setBlockUsbHid(enable); }
    bool isBlockUsbHid() const { return usbDriver.isBlockUsbHid(); }

    // Volume & VU Meters
    void setHardwareVolume(float vol);
    float getHardwareVolume() const { return usbDriver.getHardwareVolume(); }
    void setHardwareVolumeLimit(float maxLimit) { usbDriver.setHardwareVolumeLimit(maxLimit); }
    void setHardwareVolumeCurve(int curve) { usbDriver.setHardwareVolumeCurve(curve); }
    void setHardwareBalance(float balance) { usbDriver.setHardwareBalance(balance); }
    void setForceVolumeSync(bool enable) { usbDriver.setForceVolumeSync(enable); }
    bool isStereoHardwareVolumeSupported() const { return usbDriver.isStereoHardwareVolumeSupported(); }
    void setDitherEnabled(bool enable) {
        ditherEnabled.store(enable, std::memory_order_release);
        usbDriver.setDitherEnabled(enable);
    }
    bool isHardwareVolumeSupported() const { return usbDriver.isHardwareVolumeSupported(); }
    int16_t getHardwareVolumeMin() const { return usbDriver.getVolumeMin(); }
    int16_t getHardwareVolumeMax() const { return usbDriver.getVolumeMax(); }
    int16_t getHardwareVolumeRes() const { return usbDriver.getVolumeRes(); }
    void setSoftwareVolume(float vol) {
        if (isDsdTrack && effectiveDsdMode != DsdMode::DSD_TO_PCM) {
            dsp.setSoftwareVolume(1.0f);
            return;
        }
        dsp.setSoftwareVolume(vol);
    }
    float getSoftwareVolume() const { return dsp.getSoftwareVolume(); }
    float getCurrentLeftVolumePostAll() const { return vuLevels.peakLeft; }
    float getCurrentRightVolumePostAll() const { return vuLevels.peakRight; }

    // DSP Access
    DspProcessor& getDsp() { return dsp; }
    int getFileSampleRate() const { return fileSampleRate; }
    int getDeviceSampleRate() const { return deviceSampleRate; }
    int getDSDRate() const { return isDsdTrack ? dsdRate : 0; }
    bool isDSD() const { return isDsdTrack; }
    void setDsdMode(int mode) {
        dsdMode = static_cast<DsdMode>(mode);
        effectiveDsdMode = dsdMode;
    }
    int getDsdMode() const { return static_cast<int>(effectiveDsdMode); }

    // Real-time Honest Signal Path Telemetry (Roon/UAPP-grade — reflects exact live audio path!)
    bool isDspProcessingActive() const;
    bool isResamplingActive() const;
    bool isDownQuantizing() const;
    bool isActuallyBitPerfect() const;
    int getActualOutputBitDepth() const;
    int getActualOutputFormatCode() const;
    int getActualUsbSubslotBytes() const { return usbDriver.isConnected() ? usbDriver.getSubslotSize() : 0; }
    bool isAAudioExclusiveActive() const { return aaudioExclusiveActive.load(std::memory_order_acquire); }

    // PCM Stream Delivery (Bit-Exact Int32 + Float compatibility)
    void queuePcmData(const float* pcm, int numFrames);
    void queuePcmInt32(const int32_t* pcm, int numFrames);
    int getQueuedFrames() const;
    bool updateAudioFormat(int sampleRate, int bitDepth, int channels);

    // Native C++ Lossless Decoder (FLAC / WAV / AIFF / ALAC / WavPack / TTA / DSF / DFF / Vorbis / MP3)
    NativeLosslessDecoder& getNativeDecoder() { return nativeDecoder; }
    int readAndQueueNativeFrames(int maxFrames);

private:
    AudioEngine();
    ~AudioEngine();

    void audioThreadLoop();
    bool setupAAudioStream(int sampleRate, int channels);
    void closeAAudioStream();
    bool isAAudioStreamHealthyLocked() const;
    void configureUsbFormatForActiveTrackLocked();
    int renderAudioBlockInt32(int32_t* outBuffer, int maxFrames);
    aaudio_result_t writeAllToAAudioLocked(const void* data, int numFrames, int frameBytes, int64_t timeoutNs);
    aaudio_result_t writeDoubleToAAudioLocked(const double* pcm, int numFrames, int64_t timeoutNs);
    aaudio_result_t writeInt32ToAAudioLocked(const int32_t* pcm, int numFrames, int64_t timeoutNs);

    std::atomic<bool> running{false};
    std::atomic<bool> playing{false};
    std::atomic<bool> usbFatalErrorPending{false};
    std::atomic<bool> ditherEnabled{true};
    std::thread workerThread;

    OutputType outputType = OutputType::AAUDIO;
    bool bitPerfectEnabled = true;

    // Active track properties & sample-accurate nanosecond clock
    std::atomic<int64_t> currentPositionMs{0};
    std::atomic<int64_t> totalDurationMs{0};
    std::atomic<int64_t> playedPositionNs{0};
    int64_t frameRemainderNs = 0;

    // True gapless track-boundary tracking
    std::atomic<int64_t> gaplessRemainingFrames{-1};
    std::atomic<int64_t> gaplessNextDurationMs{0};
    std::atomic<bool> gaplessBoundaryCrossed{false};

    int fileSampleRate = 44100;
    int deviceSampleRate = 44100;
    int channels = 2;
    int bitDepth = 16;
    bool isDsdTrack = false;
    int dsdRate = 0;
    DsdMode dsdMode = DsdMode::DOP;
    DsdMode effectiveDsdMode = DsdMode::DOP;

    // Audio Subsystems
    UsbAudioDriver usbDriver;
    DspProcessor dsp;
    DsdDecoder dsdDecoder;
    SincResampler resampler;
    NoiseShapingQuantizer aaudioQuantizer;
    NativeLosslessDecoder nativeDecoder;
    std::vector<int32_t> nativeReadBuffer;

    AAudioStream* aaudioStream = nullptr;
    aaudio_format_t aaudioFormat = AAUDIO_FORMAT_PCM_FLOAT;
    std::atomic<bool> aaudioExclusiveActive{false};
    std::vector<float> aaudioFloatScratch;
    std::vector<int16_t> aaudioI16Scratch;
    std::vector<int32_t> aaudioI32Scratch;
    std::vector<uint8_t> aaudioI24Scratch;

    std::recursive_mutex aaudioMutex;
    std::mutex usbRenderMutex;

    // Lock-Free Wait-Free SPSC Int32 Audio Ring Buffer
    // 524,288 int32s = 262,144 stereo frames = ~5.46s @ 48 kHz, ~1.36s @ 192 kHz (power-of-2 bitmask!)
    static constexpr size_t BUFFER_SIZE = 524288;
    static constexpr size_t BUFFER_MASK = BUFFER_SIZE - 1;
    std::vector<int32_t> ringBuffer;
    alignas(64) std::atomic<size_t> writeHead{0};
    alignas(64) std::atomic<size_t> readHead{0};
    std::atomic<bool> pendingFlush{false};

    // Real-time VU meter
    VUMeterLevel vuLevels;
    uint8_t dopMarker = 0x05;
};
