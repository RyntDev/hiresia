#pragma once

#include "quantizer.h"
#include <string>
#include <vector>
#include <atomic>
#include <mutex>
#include <cstdint>

struct UsbAltSettingInfo {
    int interfaceNumber = 1;
    int altSettingIndex = 0;
    int endpointAddress = 0;
    int feedbackEndpoint = 0;
    int feedbackEpInterval = 4;
    int feedbackMaxPacketSize = 4;
    bool isIsochronous = true;
    bool isAsyncOut = false;
    bool isNativeDsd = false;
    bool isLinearPcm = true;
    bool hasSamplingFreqControl = true;
    uint8_t terminalLink = 0;
    uint32_t bmFormats = 0;
    int maxPacketSize = 1024;
    int channels = 2;
    int bitResolution = 16;
    int subslotSize = 2; // bytes per sample
    int epInterval = 1;
    std::vector<int> sampleRates;
};

struct UsbFeatureUnitInfo {
    uint8_t id = 0;
    uint8_t sourceId = 0;
    bool hasMasterMute = false;
    bool hasChannelMute = false;
    bool hasMasterVol = false;
    bool hasChannelVol = false;
    bool hasVolCtrl = false;
    bool hasMuteCtrl = false;
};

struct UsbClockSelectorInfo {
    uint8_t id = 0;
    std::vector<uint8_t> clockSources;
};

struct IsoUrbBuffer {
    std::vector<uint8_t> urbStorage;
    std::vector<uint8_t> dataBuffer;
    bool inFlight = false;
};

class UsbAudioDriver {
public:
    UsbAudioDriver();
    ~UsbAudioDriver();

    // Initialize with open Linux USB file descriptor and raw descriptors from Android UsbDeviceConnection
    bool initDevice(int fileDescriptor, int vendorId, int productId,
                    const std::string& deviceName,
                    const uint8_t* rawDesc = nullptr, int rawDescLen = 0);
    void closeDevice(bool reconnectKernelDriver = true);

    bool isConnected() const { return isDeviceOpen.load(std::memory_order_acquire); }
    bool isStreamingActive() const { return isStreaming.load(std::memory_order_acquire); }
    bool hasFatalError() const { return fatalError.load(std::memory_order_acquire); }
    void clearFatalError() { fatalError.store(false, std::memory_order_release); consecutiveSubmitErrors = 0; }
    bool isUAC2() const { return isClass2; }
    bool isNativeDsdSupported() const;
    bool isNativeDsdActive() const { return nativeDsdActive; }
    std::string getDeviceName() const { return deviceName; }
    int getSampleRate() const { return currentSampleRate; }
    int getBitDepth() const { return currentBitDepth; }
    int getSubslotSize() const { return currentSubslotSize; }
    int getDacBitResolution() const { return currentDacBitResolution; }

    // Stream Configuration & Dynamic Clock Switching (with Native DSD UAC2 TYPE_I_RAW_DATA support)
    bool setAudioFormat(int sampleRate, int bitDepth, int channels, bool requestNativeDsd = false);
    bool startStreaming();
    void stopStreaming();

    // Write audio frames directly to USB DAC endpoint
    int writeFrames(const void* audioData, int frameCount);
    // Bit-exact integer passthrough (auto-applies 64-bit psychoacoustic dither ONLY if sourceBitDepth > DAC bit depth)
    int writeInt32FramesBitPerfect(const int32_t* intPcm, int frameCount, int sourceBitDepth = 0);
    // Reference 64-bit double output with TPDF + 3rd-order psychoacoustic noise-shaping quantizer
    int writeDoubleFramesBitPerfect(const double* doublePcm, int frameCount);
    // 32-bit float compatibility wrapper
    int writeFloatFramesBitPerfect(const float* floatPcm, int frameCount);

    static constexpr float DAC_MAX_VOLUME_SAFETY_LIMIT = 0.80f;

    // Hardware Mixer / Volume control via USB Audio Control Interface (bypasses software digital scaling)
    bool setHardwareVolume(float volume); // 0.0f to hardwareVolumeLimit
    float getHardwareVolume() const { return hardwareVolume; }
    void setHardwareVolumeLimit(float maxLimit);
    float getHardwareVolumeLimit() const { return hardwareVolumeLimit; }
    void setHardwareVolumeCurve(int curve);
    void setHardwareBalance(float balance);
    float getHardwareBalance() const { return hardwareBalance; }
    void setForceVolumeSync(bool enable);
    void setDitherEnabled(bool enable) { ditherEnabled.store(enable, std::memory_order_release); }
    bool isDitherEnabled() const { return ditherEnabled.load(std::memory_order_acquire); }
    bool isHardwareVolumeSupported() const { return hasHardwareVolume; }
    bool isStereoHardwareVolumeSupported() const { return stereoHardwareVolumeSupported; }
    int16_t getVolumeMin() const { return volumeMin; }
    int16_t getVolumeMax() const { return volumeMax; }
    int16_t getVolumeRes() const { return volumeRes; }

    // Supported formats probe & intelligent integer-multiple rate selection
    bool isSampleRateSupported(int rate) const;
    int findBestSupportedSampleRate(int requestedRate) const;
    std::vector<int> getSupportedSampleRates() const { return supportedSampleRates; }

    // USB HID interface blocking (detaches usbhid driver to block phantom headset button events)
    void setBlockUsbHid(bool enable);
    bool isBlockUsbHid() const { return blockUsbHid.load(std::memory_order_acquire); }

private:
    int queryActiveConfiguration();
    void parseDescriptors(const uint8_t* desc, int length, int activeConfigValue);
    void addSupportedSampleRate(int rate);
    bool querySampleRatesForClockId(uint8_t csId, std::vector<int>& outRates);
    void querySupportedSampleRatesUAC2();
    bool claimAudioInterfaces();
    void releaseAudioInterfaces(bool reconnectKernelDriver);
    void claimHidInterfacesLocked();
    void releaseHidInterfacesLocked(bool reconnectKernelDriver);
    void computeIsoTimingForAlt(int epInterval, int maxPkt, int& packetsPerSec, int& packetsPerUrb, int& numUrbs) const;
    void computeIsoTimingLocked(int& packetsPerSec, int& packetsPerUrb, int& numUrbs) const;
    void queryHardwareVolumeRange();
    bool selectClockSelectorForRate(int targetRate);
    bool setSampleRateUAC2(int sampleRate, bool verifyWithGetCur);
    bool setSampleRateUAC1(int sampleRate, bool hasFreqCtrl);
    void unmuteAllPlaybackFeatureUnitsLocked();
    void unmuteHardware();
    bool setHardwareVolumeLocked(float volume);
    static bool usesLittleEndianNativeDsd(int vendorId, int productId);
    static bool needsSetInterfaceBeforeClock(int vendorId, int productId);
    static bool isSaneSampleRate(int rate);
    void reapUrbs(bool block = false);
    void submitFeedbackUrbLocked();
    void handleFeedbackCompletion(struct usbdevfs_urb* urb);
    void ensureUrbRingAllocated(int numUrbs);

    int usbFd = -1;
    int vid = 0;
    int pid = 0;
    int cachedUsbSpeed = -1;
    std::string deviceName;
    std::atomic<bool> isDeviceOpen{false};
    std::atomic<bool> isStreaming{false};
    std::atomic<bool> fatalError{false};
    int consecutiveSubmitErrors = 0;
    std::atomic<bool> blockUsbHid{true};
    bool isClass2 = true;

    int audioControlInterface = 0;
    int audioStreamingInterface = 1;
    int streamingAltSetting = 1;
    int isocOutEndpoint = 0x01;
    int feedbackInEndpoint = 0;
    int feedbackEpInterval = 4;
    int feedbackMaxPacketSize = 4;
    bool endpointIsIsochronous = true;
    bool currentAltHasFreqCtrl = true;
    int packetSize = 1024;
    int clockSourceId = 1;
    int playbackClockEntityId = -1; // Input/Output terminal bCSourceID (may be Clock Source or Clock Selector)
    std::vector<uint8_t> clockSourceIds;
    std::vector<UsbClockSelectorInfo> clockSelectors;
    std::vector<int> allAudioInterfaces; // AC + all AS (OUT & IN) interfaces for clean kernel unbind

    int currentSampleRate = 44100;
    double feedbackSampleRate = 44100.0;
    bool hasFeedbackLock = false;
    bool feedbackDisabled = false;
    int feedbackErrorCount = 0;
    int currentBitDepth = 16;
    int currentDacBitResolution = 16;
    int currentChannels = 2;
    int currentSubslotSize = 2;
    int currentEpInterval = 1;
    bool nativeDsdActive = false;
    bool nativeDsdLittleEndian = false;
    bool formatConfigured = false;
    double isoPhaseFrac = 0.0;
    uint32_t isoErrorLogCounter = 0;

    bool hasHardwareVolume = false;
    bool hardwareVolumeWorking = false;
    bool stereoHardwareVolumeSupported = false;
    int volumeFeatureUnitId = -1;
    UsbFeatureUnitInfo activeVolumeFu;
    std::vector<UsbFeatureUnitInfo> playbackFeatureUnits;
    int16_t volumeMin = -96 * 256;
    int16_t volumeMax = 0;
    int16_t volumeRes = 128;
    float hardwareVolume = 0.20f;
    float hardwareVolumeLimit = DAC_MAX_VOLUME_SAFETY_LIMIT;
    int hardwareVolumeCurve = 0; // 0 = Native Linear dB, 1 = Perceptual Top-Spread, 2 = IEM Low-Fine
    float hardwareBalance = 0.0f;
    bool forceVolumeSync = false;
    std::atomic<bool> ditherEnabled{true};
    NoiseShapingQuantizer quantizer;

    std::vector<UsbAltSettingInfo> altSettings;
    std::vector<int> hidInterfaces;
    std::vector<int> claimedHidInterfaces;
    std::vector<int> supportedSampleRates;
    std::vector<uint8_t> pcmConversionBuffer;
    std::vector<double> floatToDoubleScratch;
    std::vector<uint8_t> residualFramesBuffer;
    size_t residualReadOffset = 0;

    // Pre-allocated URB ring with generation-stamped integer tags (ZERO use-after-free / zombie URB risk!)
    static constexpr int MAX_RING_URBS = 16;
    std::vector<IsoUrbBuffer> urbRing;
    int activeNumUrbs = 10;
    IsoUrbBuffer feedbackUrb;
    size_t urbRingIndex = 0;
    uint64_t streamGeneration = 1;

    mutable std::recursive_mutex usbMutex;
    mutable std::mutex ctrlMutex; // Serializes EP0 control transfers without stalling ISO audio streaming!
};
