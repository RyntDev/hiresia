#include "usb_audio_driver.h"
#include <android/log.h>
#include <unistd.h>
#include <poll.h>
#include <cerrno>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <cstdlib>

#define LOG_TAG "UsbAudioDriver"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// UAC1 / UAC2 constants
constexpr uint8_t UAC_REQUEST_CODE_CUR = 0x01;
constexpr uint8_t UAC_REQUEST_CODE_RANGE = 0x02;
constexpr uint8_t UAC_FU_MUTE_CONTROL = 0x01;
constexpr uint8_t UAC_FU_VOLUME_CONTROL = 0x02;
constexpr uint8_t UAC2_CS_CONTROL_SAM_FREQ = 0x01;
constexpr uint8_t UAC2_CX_CLOCK_SELECTOR = 0x01;
constexpr uint32_t UAC2_FORMAT_TYPE_I_PCM = 0x00000001u;
constexpr uint32_t UAC2_FORMAT_TYPE_I_RAW_DATA = 0x80000000u;

#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)
#endif
#ifndef USB_SPEED_FULL
#define USB_SPEED_FULL 2
#define USB_SPEED_HIGH 3
#endif

namespace {
constexpr uintptr_t FEEDBACK_SLOT_MARKER = 0xFFu;

inline void* makeUrbTag(uint64_t generation, size_t slotIdx) {
    uintptr_t tag = (static_cast<uintptr_t>(generation & 0x00FFFFFFULL) << 8) |
                    (static_cast<uintptr_t>(slotIdx) & 0xFFu);
    return reinterpret_cast<void*>(tag);
}

inline uint64_t extractUrbGen(void* ctx) {
    return static_cast<uint64_t>((reinterpret_cast<uintptr_t>(ctx) >> 8) & 0x00FFFFFFu);
}

inline size_t extractUrbSlot(void* ctx) {
    return static_cast<size_t>(reinterpret_cast<uintptr_t>(ctx) & 0xFFu);
}
} // namespace

UsbAudioDriver::UsbAudioDriver() {
    supportedSampleRates = {44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000};
    pcmConversionBuffer.resize(65536, 0);
}

UsbAudioDriver::~UsbAudioDriver() {
    closeDevice();
}

void UsbAudioDriver::addSupportedSampleRate(int rate) {
    if (!isSaneSampleRate(rate)) return;
    for (int r : supportedSampleRates) {
        if (r == rate) return;
    }
    supportedSampleRates.push_back(rate);
    std::sort(supportedSampleRates.begin(), supportedSampleRates.end());
}

bool UsbAudioDriver::isSaneSampleRate(int rate) {
    return rate >= 8000 && rate <= 1536000;
}

bool UsbAudioDriver::usesLittleEndianNativeDsd(int vendorId, int /*productId*/) {
    switch (vendorId) {
        case 0x16D0: // Amanero Combo384
        case 0x2616: // WaveIO / JLSounds
            return true;
        default:
            return false;
    }
}

bool UsbAudioDriver::needsSetInterfaceBeforeClock(int vendorId, int /*productId*/) {
    // Chips/OEM firmwares known in Linux sound/usb quirks.c (QUIRK_FLAG_SET_IFACE_FIRST)
    // to ignore or reset sample rate unless SET_INTERFACE(Alt N) is active first:
    switch (vendorId) {
        case 0x0BDA: // Realtek ALC5686 / ALC4050 / ALC4042
        case 0x3302: // KT Micro (KT02H20 / Kiwi Ears AD1 / TTGK)
        case 0x31B2: // JCALLY / KT02H20 / Savitech variants
        case 0x0572: // Conexant CX31993
        case 0x06CB: // Synaptics CX31993
        case 0x05AC: // Apple USB-C dongle
        case 0x04E8: // Samsung USB-C dongle
        case 0x18D1: // Google USB-C dongle
        case 0x2FC6: // Comtrue / budget USB-C bridges
            return true;
        default:
            return false;
    }
}

bool UsbAudioDriver::isNativeDsdSupported() const {
    for (const auto& alt : altSettings) {
        if (alt.isNativeDsd && alt.subslotSize == 4 && alt.endpointAddress != 0) {
            return true;
        }
    }
    return false;
}

int UsbAudioDriver::queryActiveConfiguration() {
    if (usbFd < 0) return -1;
    uint8_t cfg = 0;
    struct usbdevfs_ctrltransfer ctrl;
    std::memset(&ctrl, 0, sizeof(ctrl));
    ctrl.bRequestType = 0x80; // Device to Host | Standard | Device
    ctrl.bRequest = 0x08;     // GET_CONFIGURATION
    ctrl.wValue = 0;
    ctrl.wIndex = 0;
    ctrl.wLength = 1;
    ctrl.timeout = 150;
    ctrl.data = &cfg;

    std::lock_guard<std::mutex> cLock(ctrlMutex);
    int res = ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);
    if (res >= 1 && cfg > 0) {
        LOGI("USB GET_CONFIGURATION active bConfigurationValue=%u", cfg);
        return static_cast<int>(cfg);
    }
    return -1;
}

void UsbAudioDriver::parseDescriptors(const uint8_t* desc, int length, int activeConfigValue) {
    if (!desc || length <= 0) {
        LOGI("No raw descriptors provided; using standard UAC2 defaults");
        return;
    }

    LOGI("Parsing USB raw descriptors (length=%d bytes, activeCfg=%d)...", length, activeConfigValue);
    int offset = 0;
    int currentInterface = -1;
    int currentAlt = 0;
    bool inAudioControl = false;
    bool inAudioStreaming = false;
    bool inActiveConfig = (activeConfigValue <= 0);
    bool seenAnyConfig = false;
    int parsedConfigValue = -1;

    altSettings.clear();
    hidInterfaces.clear();
    allAudioInterfaces.clear();
    supportedSampleRates.clear();
    clockSourceIds.clear();
    clockSelectors.clear();
    playbackFeatureUnits.clear();
    clockSourceId = -1;
    playbackClockEntityId = -1;

    UsbAltSettingInfo currentAltInfo;
    bool hasActiveAltInfo = false;
    int pendingFeedbackEp = 0;
    int pendingFeedbackInterval = 4;
    int pendingFeedbackMaxPkt = 4;
    bool pendingFeedbackExplicit = false;

    volumeFeatureUnitId = -1;
    activeVolumeFu = UsbFeatureUnitInfo();
    hasHardwareVolume = false;
    hardwareVolumeWorking = false;
    stereoHardwareVolumeSupported = false;

    struct TopoInputTerm {
        uint8_t id = 0;
        uint16_t type = 0;
        uint8_t clockSourceId = 0;
    };
    struct TopoOutputTerm {
        uint8_t id = 0;
        uint16_t type = 0;
        uint8_t sourceId = 0;
        uint8_t clockSourceId = 0;
    };
    struct TopoUnitLink {
        uint8_t id = 0;
        std::vector<uint8_t> sources;
    };
    struct TopoClockMult {
        uint8_t id = 0;
        uint8_t sourceId = 0;
    };

    std::vector<TopoInputTerm> inputTerms;
    std::vector<TopoOutputTerm> outputTerms;
    std::vector<UsbFeatureUnitInfo> featureUnits;
    std::vector<TopoUnitLink> mixerSelectorUnits;
    std::vector<TopoClockMult> clockMults;

    auto addAudioInterface = [&](int ifNum) {
        if (ifNum >= 0 && std::find(allAudioInterfaces.begin(), allAudioInterfaces.end(), ifNum) == allAudioInterfaces.end()) {
            allAudioInterfaces.push_back(ifNum);
        }
    };

    auto commitCurrentAlt = [&]() {
        if (hasActiveAltInfo && currentAltInfo.altSettingIndex > 0 &&
            currentAltInfo.endpointAddress != 0 && (currentAltInfo.endpointAddress & 0x80) == 0) {
            if (currentAltInfo.channels <= 0) currentAltInfo.channels = 2;
            // Attach feedback IN endpoint regardless of descriptor order (before or after OUT EP),
            // ONLY when OUT endpoint is Asynchronous or feedback EP explicitly declares UsageType=Feedback (0x10).
            if (pendingFeedbackEp != 0 && (currentAltInfo.isAsyncOut || pendingFeedbackExplicit)) {
                currentAltInfo.feedbackEndpoint = pendingFeedbackEp;
                currentAltInfo.feedbackEpInterval = pendingFeedbackInterval;
                currentAltInfo.feedbackMaxPacketSize = pendingFeedbackMaxPkt;
            }
            if (currentAltInfo.isLinearPcm || currentAltInfo.isNativeDsd) {
                altSettings.push_back(currentAltInfo);
            } else {
                LOGI("Skipping non-PCM alt-setting: Iface %d Alt %d (bmFormats=0x%08X)",
                     currentAltInfo.interfaceNumber, currentAltInfo.altSettingIndex, currentAltInfo.bmFormats);
            }
        }
        hasActiveAltInfo = false;
        pendingFeedbackEp = 0;
        pendingFeedbackInterval = 4;
        pendingFeedbackMaxPkt = 4;
        pendingFeedbackExplicit = false;
    };

    while (offset + 2 <= length) {
        uint8_t bLength = desc[offset];
        if (bLength < 2 || offset + bLength > length) break;
        uint8_t bDescriptorType = desc[offset + 1];

        if (bDescriptorType == 0x02) { // CONFIGURATION DESCRIPTOR
            commitCurrentAlt();
            inAudioControl = false;
            inAudioStreaming = false;
            if (bLength >= 6) {
                int cfgVal = desc[offset + 5];
                if (activeConfigValue > 0) {
                    inActiveConfig = (cfgVal == activeConfigValue);
                } else {
                    // Fallback when GET_CONFIGURATION unavailable: parse ONLY the FIRST configuration
                    inActiveConfig = !seenAnyConfig;
                }
                seenAnyConfig = true;
                if (inActiveConfig) {
                    parsedConfigValue = cfgVal;
                    LOGI("Parsing active USB Configuration bConfigurationValue=%d", cfgVal);
                } else {
                    LOGI("Skipping inactive USB Configuration bConfigurationValue=%d (active=%d)",
                         cfgVal, activeConfigValue);
                }
            }
            offset += bLength;
            continue;
        }

        if (!inActiveConfig) {
            offset += bLength;
            continue;
        }

        if (bDescriptorType == 0x04) { // INTERFACE
            commitCurrentAlt();

            if (bLength >= 9) {
                currentInterface = desc[offset + 2];
                currentAlt = desc[offset + 3];
                uint8_t numEndpoints = desc[offset + 4];
                uint8_t intfClass = desc[offset + 5];
                uint8_t intfSubClass = desc[offset + 6];
                uint8_t intfProtocol = desc[offset + 7];

                if (intfClass == 0x01 && intfSubClass == 0x01) { // Audio Control
                    inAudioControl = true;
                    inAudioStreaming = false;
                    audioControlInterface = currentInterface;
                    addAudioInterface(currentInterface);
                    if (intfProtocol == 0x20) isClass2 = true;
                    else if (intfProtocol == 0x00) isClass2 = false;
                    LOGI("Found Audio Control Interface: %d (UAC %s)",
                         audioControlInterface, isClass2 ? "2.0" : "1.0");
                } else if (intfClass == 0x01 && intfSubClass == 0x02) { // Audio Streaming
                    inAudioControl = false;
                    inAudioStreaming = true;
                    addAudioInterface(currentInterface);
                    currentAltInfo = UsbAltSettingInfo();
                    currentAltInfo.interfaceNumber = currentInterface;
                    currentAltInfo.altSettingIndex = currentAlt;
                    hasActiveAltInfo = true;
                    if (intfProtocol == 0x20) isClass2 = true;
                    else if (intfProtocol == 0x00) isClass2 = false;
                    LOGI("Found Audio Streaming Interface: %d, AltSetting: %d, Endpoints: %d",
                         currentInterface, currentAlt, numEndpoints);
                } else {
                    inAudioControl = false;
                    inAudioStreaming = false;
                    if (intfClass == 0x03) { // USB HID (Inline mic / headset button controller)
                        if (std::find(hidInterfaces.begin(), hidInterfaces.end(), currentInterface) == hidInterfaces.end()) {
                            hidInterfaces.push_back(currentInterface);
                        }
                        LOGI("Found USB HID Interface: %d (SubClass: 0x%02X, Protocol: 0x%02X)",
                             currentInterface, intfSubClass, intfProtocol);
                    }
                }
            }
        } else if (bDescriptorType == 0x24) { // CS_INTERFACE
            if (bLength < 3) {
                offset += bLength;
                continue;
            }
            uint8_t subtype = desc[offset + 2];
            if (inAudioControl) {
                if (subtype == 0x01) { // HEADER
                    if (bLength >= 5) {
                        uint16_t bcdADC = desc[offset + 3] | (desc[offset + 4] << 8);
                        isClass2 = (bcdADC >= 0x0200);
                        LOGI("Audio Control Header: bcdADC = 0x%04X (isClass2=%d)", bcdADC, isClass2 ? 1 : 0);
                    }
                } else if (subtype == 0x02) { // INPUT_TERMINAL
                    if (bLength >= 7) {
                        TopoInputTerm it;
                        it.id = desc[offset + 3];
                        it.type = static_cast<uint16_t>(desc[offset + 4]) |
                                  (static_cast<uint16_t>(desc[offset + 5]) << 8);
                        // UAC2 Input Terminal: byte 7 is bCSourceID (Clock Source or Clock Selector ID!)
                        if (isClass2 && bLength >= 8) {
                            it.clockSourceId = desc[offset + 7];
                        }
                        inputTerms.push_back(it);
                        LOGI("Found Input Terminal ID %d (Type: 0x%04X, CSourceID: %d)",
                             it.id, it.type, it.clockSourceId);
                    }
                } else if (subtype == 0x03) { // OUTPUT_TERMINAL
                    if (bLength >= 8) {
                        TopoOutputTerm ot;
                        ot.id = desc[offset + 3];
                        ot.type = static_cast<uint16_t>(desc[offset + 4]) |
                                  (static_cast<uint16_t>(desc[offset + 5]) << 8);
                        ot.sourceId = desc[offset + 7];
                        // UAC2 Output Terminal: byte 8 is bCSourceID!
                        if (isClass2 && bLength >= 9) {
                            ot.clockSourceId = desc[offset + 8];
                        }
                        outputTerms.push_back(ot);
                        LOGI("Found Output Terminal ID %d (Type: 0x%04X, SourceID: %d, CSourceID: %d)",
                             ot.id, ot.type, ot.sourceId, ot.clockSourceId);
                    }
                } else if (subtype == 0x04 || subtype == 0x05) { // MIXER_UNIT / SELECTOR_UNIT
                    if (bLength >= 6) {
                        TopoUnitLink link;
                        link.id = desc[offset + 3];
                        uint8_t nrInPins = desc[offset + 4];
                        for (uint8_t p = 0; p < nrInPins && (5 + p) < bLength; ++p) {
                            link.sources.push_back(desc[offset + 5 + p]);
                        }
                        mixerSelectorUnits.push_back(std::move(link));
                    }
                } else if (subtype == 0x07 || subtype == 0x08) { // PROCESSING_UNIT / EXTENSION_UNIT
                    if (bLength >= 8) {
                        TopoUnitLink link;
                        link.id = desc[offset + 3];
                        uint8_t nrInPins = desc[offset + 6];
                        for (uint8_t p = 0; p < nrInPins && (7 + p) < bLength; ++p) {
                            link.sources.push_back(desc[offset + 7 + p]);
                        }
                        mixerSelectorUnits.push_back(std::move(link));
                    }
                } else if (subtype == 0x06) { // FEATURE_UNIT
                    if (bLength >= 4) {
                        UsbFeatureUnitInfo fu;
                        fu.id = desc[offset + 3];
                        fu.sourceId = (bLength >= 5) ? desc[offset + 4] : 0;
                        if (isClass2) {
                            // UAC2 Feature Unit: 4-byte bmaControls per channel starting at offset 5
                            // Bits [1:0] = Mute (0x03 = RW), Bits [3:2] = Volume (0x0C = RW)
                            int endOffset = static_cast<int>(bLength) - 1; // last byte is iFeature
                            int chIdx = 0;
                            for (int k = 5; k + 3 < endOffset; k += 4, ++chIdx) {
                                uint8_t b0 = desc[offset + k];
                                bool hasMute = ((b0 & 0x03) != 0);
                                bool hasVol = ((b0 & 0x0C) != 0);
                                if (chIdx == 0) {
                                    fu.hasMasterMute = hasMute;
                                    fu.hasMasterVol = hasVol;
                                } else {
                                    if (hasMute) fu.hasChannelMute = true;
                                    if (hasVol) fu.hasChannelVol = true;
                                }
                            }
                            if (chIdx == 0) {
                                fu.hasMasterMute = true;
                                fu.hasMasterVol = true;
                            }
                        } else {
                            // UAC1 Feature Unit: byte 5 = bControlSize, bmaControls start at offset 6
                            // Bit 0 (0x01) = Mute, Bit 1 (0x02) = Volume
                            if (bLength >= 7 && desc[offset + 5] >= 1) {
                                int ctrlSize = desc[offset + 5];
                                int endOffset = static_cast<int>(bLength) - 1;
                                int chIdx = 0;
                                for (int k = 6; k + ctrlSize <= endOffset; k += ctrlSize, ++chIdx) {
                                    uint8_t b0 = desc[offset + k];
                                    bool hasMute = ((b0 & 0x01) != 0);
                                    bool hasVol = ((b0 & 0x02) != 0);
                                    if (chIdx == 0) {
                                        fu.hasMasterMute = hasMute;
                                        fu.hasMasterVol = hasVol;
                                    } else {
                                        if (hasMute) fu.hasChannelMute = true;
                                        if (hasVol) fu.hasChannelVol = true;
                                    }
                                }
                            } else {
                                fu.hasMasterMute = true;
                                fu.hasMasterVol = true;
                            }
                        }
                        fu.hasVolCtrl = fu.hasMasterVol || fu.hasChannelVol;
                        fu.hasMuteCtrl = fu.hasMasterMute || fu.hasChannelMute;
                        featureUnits.push_back(fu);
                        LOGI("Found Feature Unit ID: %d (SourceID: %d, Vol[M=%d,C=%d], Mute[M=%d,C=%d])",
                             fu.id, fu.sourceId,
                             fu.hasMasterVol ? 1 : 0, fu.hasChannelVol ? 1 : 0,
                             fu.hasMasterMute ? 1 : 0, fu.hasChannelMute ? 1 : 0);
                    }
                } else if (subtype == 0x0A) { // CLOCK_SOURCE (UAC2)
                    if (bLength >= 4) {
                        uint8_t csId = desc[offset + 3];
                        if (std::find(clockSourceIds.begin(), clockSourceIds.end(), csId) == clockSourceIds.end()) {
                            clockSourceIds.push_back(csId);
                        }
                        LOGI("Found UAC2 Clock Source ID: %d", csId);
                    }
                } else if (subtype == 0x0B) { // CLOCK_SELECTOR (UAC2)
                    if (bLength >= 5) {
                        UsbClockSelectorInfo sel;
                        sel.id = desc[offset + 3];
                        uint8_t nrInPins = desc[offset + 4];
                        for (uint8_t p = 0; p < nrInPins && (5 + p) < bLength; ++p) {
                            sel.clockSources.push_back(desc[offset + 5 + p]);
                        }
                        clockSelectors.push_back(sel);
                        LOGI("Found UAC2 Clock Selector ID: %d (%zu input clock pins)", sel.id, sel.clockSources.size());
                    }
                } else if (subtype == 0x0C) { // CLOCK_MULTIPLIER (UAC2)
                    if (bLength >= 5) {
                        TopoClockMult cm{desc[offset + 3], desc[offset + 4]};
                        clockMults.push_back(cm);
                        LOGI("Found UAC2 Clock Multiplier ID: %d (Source: %d)", cm.id, cm.sourceId);
                    }
                }
            } else if (inAudioStreaming) {
                if (subtype == 0x01) { // AS_GENERAL (UAC2 & UAC1)
                    if (bLength >= 4) {
                        currentAltInfo.terminalLink = desc[offset + 3];
                    }
                    if (isClass2 && bLength >= 11) {
                        uint8_t fmtType = desc[offset + 5];
                        uint32_t bmFormats = static_cast<uint32_t>(desc[offset + 6]) |
                                             (static_cast<uint32_t>(desc[offset + 7]) << 8) |
                                             (static_cast<uint32_t>(desc[offset + 8]) << 16) |
                                             (static_cast<uint32_t>(desc[offset + 9]) << 24);
                        currentAltInfo.bmFormats = bmFormats;
                        currentAltInfo.channels = desc[offset + 10];
                        if (fmtType == 0x01 && (bmFormats & UAC2_FORMAT_TYPE_I_RAW_DATA) != 0 &&
                            (bmFormats & UAC2_FORMAT_TYPE_I_PCM) == 0) {
                            currentAltInfo.isNativeDsd = true;
                            currentAltInfo.isLinearPcm = false;
                            LOGI("Found UAC2 Native DSD Alt-Setting! Iface %d Alt %d (term=%d, bmFormats=0x%08X, ch=%d)",
                                 currentInterface, currentAlt, currentAltInfo.terminalLink, bmFormats, currentAltInfo.channels);
                        } else if (fmtType == 0x01 && (bmFormats & UAC2_FORMAT_TYPE_I_PCM) != 0) {
                            currentAltInfo.isLinearPcm = true;
                            LOGI("UAC2 AS_GENERAL PCM: Iface %d Alt %d (term=%d, ch=%d, bmFormats=0x%08X)",
                                 currentInterface, currentAlt, currentAltInfo.terminalLink, currentAltInfo.channels, bmFormats);
                        } else {
                            currentAltInfo.isLinearPcm = false;
                            LOGI("UAC2 AS_GENERAL non-PCM: Iface %d Alt %d (fmtType=%d, bmFormats=0x%08X)",
                                 currentInterface, currentAlt, fmtType, bmFormats);
                        }
                    } else if (!isClass2 && bLength >= 7) {
                        uint16_t formatTag = static_cast<uint16_t>(desc[offset + 5]) |
                                             (static_cast<uint16_t>(desc[offset + 6]) << 8);
                        currentAltInfo.bmFormats = formatTag;
                        currentAltInfo.isLinearPcm = (formatTag == 0x0001); // UAC1 PCM = 0x0001
                        LOGI("UAC1 AS_GENERAL: Iface %d Alt %d (term=%d, wFormatTag=0x%04X, pcm=%d)",
                             currentInterface, currentAlt, currentAltInfo.terminalLink, formatTag,
                             currentAltInfo.isLinearPcm ? 1 : 0);
                    }
                } else if (subtype == 0x02) { // FORMAT_TYPE
                    if (bLength >= 4) {
                        uint8_t formatType = desc[offset + 3];
                        if (formatType == 0x01) { // FORMAT_TYPE_I
                            if (!isClass2 && bLength >= 8) { // UAC1
                                currentAltInfo.channels = desc[offset + 4];
                                currentAltInfo.subslotSize = desc[offset + 5];
                                currentAltInfo.bitResolution = desc[offset + 6];
                                uint8_t samFreqType = desc[offset + 7];
                                LOGI("UAC1 Format Type: %d ch, %d-bit, %d bytes/subslot, freqCount: %d",
                                     currentAltInfo.channels, currentAltInfo.bitResolution,
                                     currentAltInfo.subslotSize, samFreqType);
                                if (samFreqType > 0) {
                                    for (int i = 0; i < samFreqType && offset + 8 + (i * 3) + 3 <= length; ++i) {
                                        int r = desc[offset + 8 + (i * 3)] |
                                                (desc[offset + 8 + (i * 3) + 1] << 8) |
                                                (desc[offset + 8 + (i * 3) + 2] << 16);
                                        if (isSaneSampleRate(r)) {
                                            currentAltInfo.sampleRates.push_back(r);
                                            addSupportedSampleRate(r);
                                        }
                                    }
                                } else if (offset + 14 <= length) {
                                    int lo = desc[offset + 8] | (desc[offset + 9] << 8) | (desc[offset + 10] << 16);
                                    int hi = desc[offset + 11] | (desc[offset + 12] << 8) | (desc[offset + 13] << 16);
                                    const int stdRates[] = {44100, 48000, 88200, 96000, 176400, 192000};
                                    for (int r : stdRates) {
                                        if (r >= lo && r <= hi) {
                                            currentAltInfo.sampleRates.push_back(r);
                                            addSupportedSampleRate(r);
                                        }
                                    }
                                }
                            } else if (isClass2 && bLength >= 6) { // UAC2
                                currentAltInfo.subslotSize = desc[offset + 4];
                                currentAltInfo.bitResolution = desc[offset + 5];
                                LOGI("UAC2 Format Type (%s): %d-bit, %d bytes/subslot",
                                     currentAltInfo.isNativeDsd ? "NATIVE_DSD" : "PCM",
                                     currentAltInfo.bitResolution, currentAltInfo.subslotSize);
                            }
                        } else {
                            currentAltInfo.isLinearPcm = false;
                        }
                    }
                }
            }
        } else if (bDescriptorType == 0x25) { // CS_ENDPOINT (EP_GENERAL)
            if (inAudioStreaming && !isClass2 && bLength >= 4 && desc[offset + 2] == 0x01) {
                // UAC1 CS_ENDPOINT bmAttributes bit 0 = Sampling Frequency Control supported
                currentAltInfo.hasSamplingFreqControl = ((desc[offset + 3] & 0x01) != 0);
            }
        } else if (bDescriptorType == 0x05) { // ENDPOINT
            if (inAudioStreaming && bLength >= 7) {
                uint8_t epAddr = desc[offset + 2];
                uint8_t epAttr = desc[offset + 3];
                uint16_t rawMaxPkt = static_cast<uint16_t>(desc[offset + 4]) |
                                     (static_cast<uint16_t>(desc[offset + 5]) << 8);
                int basePkt = rawMaxPkt & 0x07FF;
                int mult = 1 + ((rawMaxPkt >> 11) & 0x03);
                int effectiveMaxPkt = basePkt * mult;
                uint8_t epInterval = desc[offset + 6];

                if ((epAddr & 0x80) == 0) { // OUT Endpoint (Audio Playback)
                    currentAltInfo.interfaceNumber = currentInterface;
                    currentAltInfo.endpointAddress = epAddr;
                    currentAltInfo.isIsochronous = ((epAttr & 0x03) == 0x01);
                    currentAltInfo.isAsyncOut = ((epAttr & 0x0C) == 0x04);
                    currentAltInfo.maxPacketSize = effectiveMaxPkt;
                    currentAltInfo.epInterval = (epInterval > 0) ? epInterval : 1;
                    LOGI("Found OUT Endpoint: 0x%02X on Iface %d, Alt %d (%s%s, MaxPkt: %d [%dx%d], bInterval: %d)",
                         epAddr, currentInterface, currentAlt,
                         currentAltInfo.isIsochronous ? "ISO" : "BULK",
                         currentAltInfo.isAsyncOut ? "/Async" : ((epAttr & 0x0C) == 0x08 ? "/Adaptive" : "/Sync"),
                         currentAltInfo.maxPacketSize, basePkt, mult, currentAltInfo.epInterval);
                } else if (((epAttr & 0x03) == 0x01) &&
                           (((epAttr & 0x30) == 0x10) || (basePkt > 0 && basePkt <= 8))) {
                    // Explicit Feedback IN Endpoint (order-independent!)
                    pendingFeedbackEp = epAddr;
                    pendingFeedbackInterval = (epInterval > 0) ? epInterval : 4;
                    pendingFeedbackMaxPkt = std::clamp(basePkt, 3, 8);
                    pendingFeedbackExplicit = ((epAttr & 0x30) == 0x10);
                    LOGI("Found Async Feedback IN Endpoint: 0x%02X on Iface %d, Alt %d (MaxPkt: %d, bInterval: %d, explicit=%d)",
                         epAddr, currentInterface, currentAlt, pendingFeedbackMaxPkt, pendingFeedbackInterval,
                         pendingFeedbackExplicit ? 1 : 0);
                }
            }
        }
        offset += bLength;
    }

    commitCurrentAlt();

    // Resolve the EXACT PLAYBACK Clock Entity from topology (NEVER blindly grab a Microphone Clock Source!)
    auto resolveClockEntityToSource = [&](uint8_t entityId) -> int {
        if (entityId == 0) return -1;
        // Follow Clock Multiplier if present
        for (const auto& cm : clockMults) {
            if (cm.id == entityId && cm.sourceId != 0) {
                entityId = cm.sourceId;
                break;
            }
        }
        // Direct Clock Source?
        if (std::find(clockSourceIds.begin(), clockSourceIds.end(), entityId) != clockSourceIds.end()) {
            return static_cast<int>(entityId);
        }
        // Clock Selector? Pick its first input pin (selector switching handled dynamically in setAudioFormat)
        for (const auto& sel : clockSelectors) {
            if (sel.id == entityId && !sel.clockSources.empty()) {
                return static_cast<int>(sel.clockSources.front());
            }
        }
        return -1;
    };

    // Priority 1: Follow AS_GENERAL.bTerminalLink of playback OUT alt-setting -> InputTerminal.bCSourceID!
    for (const auto& alt : altSettings) {
        if (alt.terminalLink != 0) {
            for (const auto& it : inputTerms) {
                if (it.id == alt.terminalLink && it.clockSourceId != 0) {
                    playbackClockEntityId = it.clockSourceId;
                    int resolved = resolveClockEntityToSource(it.clockSourceId);
                    if (resolved > 0) {
                        clockSourceId = resolved;
                        LOGI("Resolved PLAYBACK Clock via AS terminalLink %d -> CSourceEntity %d -> ClockSource %d",
                             alt.terminalLink, playbackClockEntityId, clockSourceId);
                        break;
                    }
                }
            }
        }
        if (clockSourceId > 0) break;
    }
    // Priority 2: USB Streaming Input Terminal (0x0101) -> bCSourceID
    if (clockSourceId < 0) {
        for (const auto& it : inputTerms) {
            if (it.type == 0x0101 && it.clockSourceId != 0) {
                playbackClockEntityId = it.clockSourceId;
                int resolved = resolveClockEntityToSource(it.clockSourceId);
                if (resolved > 0) {
                    clockSourceId = resolved;
                    LOGI("Resolved PLAYBACK Clock via USB Streaming InputTerminal %d -> ClockSource %d",
                         it.id, clockSourceId);
                    break;
                }
            }
        }
    }
    // Priority 3: Playback Output Terminal (0x03xx Headphones/Speaker) -> bCSourceID
    if (clockSourceId < 0) {
        for (const auto& ot : outputTerms) {
            if (ot.type >= 0x0300 && ot.type <= 0x03FF && ot.clockSourceId != 0) {
                playbackClockEntityId = ot.clockSourceId;
                int resolved = resolveClockEntityToSource(ot.clockSourceId);
                if (resolved > 0) {
                    clockSourceId = resolved;
                    LOGI("Resolved PLAYBACK Clock via OutputTerminal %d (0x%04X) -> ClockSource %d",
                         ot.id, ot.type, clockSourceId);
                    break;
                }
            }
        }
    }
    if (clockSourceId < 0) {
        clockSourceId = !clockSourceIds.empty() ? clockSourceIds.front() : 1;
    }

    // Resolve ALL Feature Units on the playback topology path (for complete unmuting + volume control)
    if (!featureUnits.empty()) {
        std::sort(outputTerms.begin(), outputTerms.end(), [](const TopoOutputTerm& a, const TopoOutputTerm& b) {
            auto score = [](uint16_t t) {
                if (t == 0x0302) return 3; // Headphones
                if (t == 0x0301) return 2; // Speaker
                if (t >= 0x0300 && t <= 0x03FF) return 1; // Other playback output
                return 0;
            };
            return score(a.type) > score(b.type);
        });

        auto collectPlaybackFUs = [&](uint8_t startSourceId) {
            bool visited[256] = {false};
            struct Node { uint8_t id; int depth; };
            std::vector<Node> queue;
            if (startSourceId != 0) queue.push_back({startSourceId, 0});
            size_t head = 0;
            while (head < queue.size()) {
                Node cur = queue[head++];
                if (visited[cur.id] || cur.depth > 16) continue;
                visited[cur.id] = true;

                for (const auto& fu : featureUnits) {
                    if (fu.id == cur.id) {
                        bool exists = false;
                        for (const auto& existing : playbackFeatureUnits) {
                            if (existing.id == fu.id) { exists = true; break; }
                        }
                        if (!exists) playbackFeatureUnits.push_back(fu);
                        if (fu.sourceId != 0) queue.push_back({fu.sourceId, cur.depth + 1});
                    }
                }
                for (const auto& u : mixerSelectorUnits) {
                    if (u.id == cur.id) {
                        for (uint8_t src : u.sources) {
                            if (src != 0) queue.push_back({src, cur.depth + 1});
                        }
                    }
                }
            }
        };

        for (const auto& ot : outputTerms) {
            if (ot.type >= 0x0300 && ot.type <= 0x03FF) {
                collectPlaybackFUs(ot.sourceId);
            }
        }
        if (playbackFeatureUnits.empty()) {
            playbackFeatureUnits = featureUnits;
        }

        const UsbFeatureUnitInfo* bestVolFu = nullptr;
        for (const auto& fu : playbackFeatureUnits) {
            if (fu.hasVolCtrl) {
                bestVolFu = &fu;
                break;
            }
        }
        if (!bestVolFu) {
            bestVolFu = &playbackFeatureUnits.front();
        }
        volumeFeatureUnitId = bestVolFu->id;
        activeVolumeFu = *bestVolFu;
        hasHardwareVolume = bestVolFu->hasVolCtrl;
        LOGI("Resolved Playback Volume Feature Unit ID: %d (hasVol=%d, total playback FUs=%zu)",
             volumeFeatureUnitId, hasHardwareVolume ? 1 : 0, playbackFeatureUnits.size());
    }

    // Default target: first stereo linear PCM playback alt-setting
    for (const auto& alt : altSettings) {
        if (!alt.isNativeDsd && alt.isLinearPcm && alt.altSettingIndex > 0 && alt.endpointAddress != 0) {
            audioStreamingInterface = alt.interfaceNumber;
            streamingAltSetting = alt.altSettingIndex;
            isocOutEndpoint = alt.endpointAddress;
            endpointIsIsochronous = alt.isIsochronous;
            packetSize = alt.maxPacketSize > 0 ? alt.maxPacketSize : 1024;
            currentSubslotSize = alt.subslotSize > 0 ? alt.subslotSize : 2;
            currentDacBitResolution = alt.bitResolution > 0 ? alt.bitResolution : (currentSubslotSize * 8);
            currentEpInterval = alt.epInterval > 0 ? alt.epInterval : 1;
            currentAltHasFreqCtrl = alt.hasSamplingFreqControl;
            if (alt.channels == 2) break;
        }
    }

    LOGI("USB descriptor parsing done (cfg=%d): %zu PCM/DSD alts (NativeDSD=%d), playbackCS=%d (%zu total CS, %zu selectors), %zu audio ifaces, %zu HID ifaces",
         parsedConfigValue, altSettings.size(), isNativeDsdSupported() ? 1 : 0,
         clockSourceId, clockSourceIds.size(), clockSelectors.size(),
         allAudioInterfaces.size(), hidInterfaces.size());
}

bool UsbAudioDriver::querySampleRatesForClockId(uint8_t csId, std::vector<int>& outRates) {
    if (usbFd < 0 || !isClass2 || csId == 0) return false;
    outRates.clear();

    const int stdRates[] = {44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000};
    uint8_t buf[256] = {0};

    auto sendRangeCtrl = [&](uint16_t reqLen) -> int {
        std::memset(buf, 0, sizeof(buf));
        struct usbdevfs_ctrltransfer ctrl;
        std::memset(&ctrl, 0, sizeof(ctrl));
        ctrl.bRequestType = 0xA1; // Device to Host | Class | Interface
        ctrl.bRequest = UAC_REQUEST_CODE_RANGE;
        ctrl.wValue = (UAC2_CS_CONTROL_SAM_FREQ << 8);
        ctrl.wIndex = (static_cast<uint16_t>(csId) << 8) | static_cast<uint16_t>(audioControlInterface);
        ctrl.wLength = reqLen;
        ctrl.timeout = 200;
        ctrl.data = buf;
        std::lock_guard<std::mutex> cLock(ctrlMutex);
        return ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);
    };

    // Spec-compliant 2-stage UAC2 RANGE query (prevents EP0 STALL on Realtek/KT02H20 dongles!)
    int res = -1;
    int probe2 = sendRangeCtrl(2);
    if (probe2 >= 2) {
        uint16_t numSubRanges = static_cast<uint16_t>(buf[0]) | (static_cast<uint16_t>(buf[1]) << 8);
        if (numSubRanges >= 1 && numSubRanges <= 20) {
            uint16_t exactLen = static_cast<uint16_t>(std::min<int>(2 + numSubRanges * 12, sizeof(buf)));
            res = sendRangeCtrl(exactLen);
        }
    }
    // Fallback for DACs that ignore 2-byte RANGE probes
    if (res < 14) {
        res = sendRangeCtrl(128);
    }
    if (res < 14) {
        res = sendRangeCtrl(64);
    }
    if (res < 14) {
        return false;
    }

    uint16_t numSubRanges = static_cast<uint16_t>(buf[0]) | (static_cast<uint16_t>(buf[1]) << 8);
    if (numSubRanges < 1 || numSubRanges > 20) return false;

    for (uint16_t i = 0; i < numSubRanges; ++i) {
        int off = 2 + i * 12;
        if (off + 12 > res) break;
        uint32_t dMin = static_cast<uint32_t>(buf[off + 0]) |
                        (static_cast<uint32_t>(buf[off + 1]) << 8) |
                        (static_cast<uint32_t>(buf[off + 2]) << 16) |
                        (static_cast<uint32_t>(buf[off + 3]) << 24);
        uint32_t dMax = static_cast<uint32_t>(buf[off + 4]) |
                        (static_cast<uint32_t>(buf[off + 5]) << 8) |
                        (static_cast<uint32_t>(buf[off + 6]) << 16) |
                        (static_cast<uint32_t>(buf[off + 7]) << 24);
        if (dMin > 0 && dMin == dMax && isSaneSampleRate(static_cast<int>(dMin))) {
            if (std::find(outRates.begin(), outRates.end(), static_cast<int>(dMin)) == outRates.end()) {
                outRates.push_back(static_cast<int>(dMin));
            }
        } else if (dMin > 0 && dMax > dMin) {
            for (int r : stdRates) {
                if (static_cast<uint32_t>(r) >= dMin && static_cast<uint32_t>(r) <= dMax) {
                    if (std::find(outRates.begin(), outRates.end(), r) == outRates.end()) {
                        outRates.push_back(r);
                    }
                }
            }
        }
    }
    std::sort(outRates.begin(), outRates.end());
    return !outRates.empty();
}

void UsbAudioDriver::querySupportedSampleRatesUAC2() {
    if (usbFd < 0 || !isClass2) return;

    // Build ordered list of PLAYBACK clock sources ONLY (selector pins first if playback uses a Clock Selector!)
    std::vector<uint8_t> playbackClockCandidates;
    if (playbackClockEntityId > 0) {
        for (const auto& sel : clockSelectors) {
            if (sel.id == static_cast<uint8_t>(playbackClockEntityId)) {
                for (uint8_t pinCs : sel.clockSources) {
                    if (pinCs > 0 && std::find(playbackClockCandidates.begin(), playbackClockCandidates.end(), pinCs) == playbackClockCandidates.end()) {
                        playbackClockCandidates.push_back(pinCs);
                    }
                }
            }
        }
    }
    if (clockSourceId > 0 &&
        std::find(playbackClockCandidates.begin(), playbackClockCandidates.end(), static_cast<uint8_t>(clockSourceId)) == playbackClockCandidates.end()) {
        playbackClockCandidates.insert(playbackClockCandidates.begin(), static_cast<uint8_t>(clockSourceId));
    }

    supportedSampleRates.clear();
    bool probedPlaybackClock = false;
    for (uint8_t csId : playbackClockCandidates) {
        std::vector<int> rates;
        if (querySampleRatesForClockId(csId, rates)) {
            probedPlaybackClock = true;
            for (int r : rates) addSupportedSampleRate(r);
            LOGI("UAC2 RANGE probed %zu playback sample rates on Clock Source ID %d (%d..%d Hz)",
                 rates.size(), csId, rates.front(), rates.back());
        }
    }

    // Fallback only if primary playback clock didn't respond
    if (!probedPlaybackClock) {
        std::vector<uint8_t> fallbackIds = clockSourceIds;
        const uint8_t defaults[] = {1, 0x29, 0x10, 2, 4};
        for (uint8_t id : defaults) {
            if (std::find(fallbackIds.begin(), fallbackIds.end(), id) == fallbackIds.end()) {
                fallbackIds.push_back(id);
            }
        }
        for (uint8_t csId : fallbackIds) {
            std::vector<int> rates;
            if (querySampleRatesForClockId(csId, rates)) {
                clockSourceId = csId;
                for (int r : rates) addSupportedSampleRate(r);
                LOGI("UAC2 RANGE probed %zu sample rates on fallback Clock ID %d (%d..%d Hz)",
                     rates.size(), csId, rates.front(), rates.back());
                break;
            }
        }
    }

    if (supportedSampleRates.empty()) {
        supportedSampleRates = {44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000};
        LOGI("UAC2 RANGE unavailable; using conservative UAC2 default rate list (up to 384 kHz)");
    }
}

bool UsbAudioDriver::initDevice(int fd, int vendorId, int productId,
                                const std::string& name,
                                const uint8_t* rawDesc, int rawDescLen) {
    std::lock_guard<std::recursive_mutex> lock(usbMutex);
    closeDevice(false);

    if (fd < 0) {
        LOGE("Invalid USB file descriptor: %d", fd);
        return false;
    }

    usbFd = fd;
    vid = vendorId;
    pid = productId;
    deviceName = name.empty() ? "USB Audio DAC" : name;
    fatalError.store(false, std::memory_order_release);
    consecutiveSubmitErrors = 0;
    nativeDsdActive = false;
    formatConfigured = false;
    feedbackDisabled = false;
    feedbackErrorCount = 0;
    nativeDsdLittleEndian = usesLittleEndianNativeDsd(vid, pid);

    cachedUsbSpeed = ioctl(usbFd, USBDEVFS_GET_SPEED, 0);
    if (cachedUsbSpeed < 0) {
        cachedUsbSpeed = -1;
    }

    LOGI("Initializing USB Audio Device: %s (VID: 0x%04X, PID: 0x%04X, FD: %d, Speed: %d)",
         deviceName.c_str(), vid, pid, usbFd, cachedUsbSpeed);

    int activeCfg = queryActiveConfiguration();
    parseDescriptors(rawDesc, rawDescLen, activeCfg);

    if (!claimAudioInterfaces()) {
        LOGW("Could not claim standard USB Audio interfaces; will attempt direct stream write");
    }

    if (blockUsbHid.load(std::memory_order_acquire)) {
        claimHidInterfacesLocked();
    }

    ensureUrbRingAllocated(MAX_RING_URBS);
    isDeviceOpen.store(true, std::memory_order_release);

    // Query exact UAC2 hardware sample rate table directly from PLAYBACK Clock Source
    if (isClass2) {
        querySupportedSampleRatesUAC2();
    } else if (supportedSampleRates.empty()) {
        supportedSampleRates = {44100, 48000, 88200, 96000};
    }

    // Probe hardware volume range and IMMEDIATELY unmute all playback Feature Units
    queryHardwareVolumeRange();
    unmuteAllPlaybackFeatureUnitsLocked();
    {
        std::lock_guard<std::mutex> cLock(ctrlMutex);
        setHardwareVolumeLocked(hardwareVolume);
    }

    LOGI("USB Audio Driver initialized (FD: %d, AC: %d, AS: %d, UAC2: %d, CS: %d, NativeDSD: %d, Rates: %zu)",
         usbFd, audioControlInterface, audioStreamingInterface, isClass2 ? 1 : 0,
         clockSourceId, isNativeDsdSupported() ? 1 : 0, supportedSampleRates.size());
    return true;
}

void UsbAudioDriver::closeDevice(bool reconnectKernelDriver) {
    std::lock_guard<std::recursive_mutex> lock(usbMutex);
    if (!isDeviceOpen.load(std::memory_order_acquire) && usbFd < 0) return;

    LOGI("Closing USB Audio Device (FD: %d, reconnectKernelDriver=%d)", usbFd, reconnectKernelDriver ? 1 : 0);
    stopStreaming();

    // Serialize against any in-flight EP0 control transfer before closing/releasing interfaces
    std::lock_guard<std::mutex> cLock(ctrlMutex);
    isDeviceOpen.store(false, std::memory_order_release);
    releaseHidInterfacesLocked(reconnectKernelDriver);
    releaseAudioInterfaces(reconnectKernelDriver);
    hidInterfaces.clear();
    allAudioInterfaces.clear();
    urbRing.clear();

    usbFd = -1;
    cachedUsbSpeed = -1;
    nativeDsdActive = false;
    formatConfigured = false;
    fatalError.store(false, std::memory_order_release);
    consecutiveSubmitErrors = 0;
}

bool UsbAudioDriver::claimAudioInterfaces() {
    if (usbFd < 0) return false;

    std::vector<int> ifaces = allAudioInterfaces;
    if (audioControlInterface >= 0 && std::find(ifaces.begin(), ifaces.end(), audioControlInterface) == ifaces.end()) {
        ifaces.push_back(audioControlInterface);
    }
    if (audioStreamingInterface >= 0 && std::find(ifaces.begin(), ifaces.end(), audioStreamingInterface) == ifaces.end()) {
        ifaces.push_back(audioStreamingInterface);
    }

    for (int ifaceNum : ifaces) {
        struct usbdevfs_ioctl disconnect;
        std::memset(&disconnect, 0, sizeof(disconnect));
        disconnect.ifno = ifaceNum;
        disconnect.ioctl_code = USBDEVFS_DISCONNECT;
        disconnect.data = nullptr;
        int dcRes = ioctl(usbFd, USBDEVFS_IOCTL, &disconnect);
        LOGI("USBDEVFS_DISCONNECT on Iface %d returned %d (%s)",
             ifaceNum, dcRes, strerror(errno));

        int iface = ifaceNum;
        if (ioctl(usbFd, USBDEVFS_CLAIMINTERFACE, &iface) < 0) {
            LOGW("Failed to claim USB Interface %d: %s", iface, strerror(errno));
        } else {
            LOGI("Claimed USB Interface %d", iface);
        }
    }

    return true;
}

void UsbAudioDriver::releaseAudioInterfaces(bool reconnectKernelDriver) {
    if (usbFd < 0) return;

    struct usbdevfs_setinterface setIntf;
    setIntf.interface = audioStreamingInterface;
    setIntf.altsetting = 0;
    ioctl(usbFd, USBDEVFS_SETINTERFACE, &setIntf);

    std::vector<int> ifaces = allAudioInterfaces;
    if (audioStreamingInterface >= 0 && std::find(ifaces.begin(), ifaces.end(), audioStreamingInterface) == ifaces.end()) {
        ifaces.push_back(audioStreamingInterface);
    }
    if (audioControlInterface >= 0 && std::find(ifaces.begin(), ifaces.end(), audioControlInterface) == ifaces.end()) {
        ifaces.push_back(audioControlInterface);
    }
    for (int ifaceNum : ifaces) {
        int iface = ifaceNum;
        ioctl(usbFd, USBDEVFS_RELEASEINTERFACE, &iface);
        if (reconnectKernelDriver) {
            struct usbdevfs_ioctl connect;
            std::memset(&connect, 0, sizeof(connect));
            connect.ifno = ifaceNum;
            connect.ioctl_code = USBDEVFS_CONNECT;
            connect.data = nullptr;
            int connRes = ioctl(usbFd, USBDEVFS_IOCTL, &connect);
            LOGI("Released USB Audio Iface %d & reconnected kernel driver (connRes=%d)", ifaceNum, connRes);
        }
    }
}

void UsbAudioDriver::claimHidInterfacesLocked() {
    if (usbFd < 0 || hidInterfaces.empty()) return;

    for (int ifaceNum : hidInterfaces) {
        if (std::find(claimedHidInterfaces.begin(), claimedHidInterfaces.end(), ifaceNum) != claimedHidInterfaces.end()) {
            continue;
        }

        struct usbdevfs_ioctl disconnect;
        std::memset(&disconnect, 0, sizeof(disconnect));
        disconnect.ifno = ifaceNum;
        disconnect.ioctl_code = USBDEVFS_DISCONNECT;
        disconnect.data = nullptr;
        int dcRes = ioctl(usbFd, USBDEVFS_IOCTL, &disconnect);

        int iface = ifaceNum;
        if (ioctl(usbFd, USBDEVFS_CLAIMINTERFACE, &iface) >= 0) {
            claimedHidInterfaces.push_back(ifaceNum);
            LOGI("Blocked & claimed USB HID Interface %d (dcRes=%d)", ifaceNum, dcRes);
        } else {
            LOGW("Failed to claim USB HID Interface %d (dcRes=%d): %s",
                 ifaceNum, dcRes, strerror(errno));
        }
    }
}

void UsbAudioDriver::releaseHidInterfacesLocked(bool reconnectKernelDriver) {
    if (usbFd >= 0) {
        for (int ifaceNum : claimedHidInterfaces) {
            int iface = ifaceNum;
            int relRes = ioctl(usbFd, USBDEVFS_RELEASEINTERFACE, &iface);
            int connRes = -1;
            if (reconnectKernelDriver) {
                struct usbdevfs_ioctl connect;
                std::memset(&connect, 0, sizeof(connect));
                connect.ifno = ifaceNum;
                connect.ioctl_code = USBDEVFS_CONNECT;
                connect.data = nullptr;
                connRes = ioctl(usbFd, USBDEVFS_IOCTL, &connect);
            }
            LOGI("Released USB HID Interface %d (relRes=%d, reconnect=%d, connRes=%d)",
                 ifaceNum, relRes, reconnectKernelDriver ? 1 : 0, connRes);
        }
    }
    claimedHidInterfaces.clear();
}

void UsbAudioDriver::setBlockUsbHid(bool enable) {
    std::lock_guard<std::recursive_mutex> lock(usbMutex);
    bool prev = blockUsbHid.exchange(enable, std::memory_order_acq_rel);
    if (prev == enable) return;
    LOGI("USB HID Blocking: %s", enable ? "ENABLED" : "DISABLED");
    if (isDeviceOpen.load(std::memory_order_acquire) && usbFd >= 0) {
        if (enable) {
            claimHidInterfacesLocked();
        } else {
            releaseHidInterfacesLocked(true);
        }
    }
}

void UsbAudioDriver::queryHardwareVolumeRange() {
    if (usbFd < 0 || volumeFeatureUnitId <= 0 || !hasHardwareVolume) {
        hasHardwareVolume = false;
        return;
    }

    uint16_t fuIndex = (static_cast<uint16_t>(volumeFeatureUnitId) << 8) | static_cast<uint16_t>(audioControlInterface);
    bool foundRange = false;

    // Probe channels declared in bmaControls first (Master first if Master-only, else Ch1/Ch2/Master)
    std::vector<uint8_t> chOrder;
    if (activeVolumeFu.hasChannelVol) {
        chOrder.push_back(0x01);
        chOrder.push_back(0x02);
        chOrder.push_back(0x00);
    } else {
        chOrder.push_back(0x00);
        chOrder.push_back(0x01);
        chOrder.push_back(0x02);
    }

    std::lock_guard<std::mutex> cLock(ctrlMutex);
    if (isClass2) {
        for (uint8_t ch : chOrder) {
            uint16_t wValue = (static_cast<uint16_t>(UAC_FU_VOLUME_CONTROL) << 8) | ch;
            uint8_t rangeBuf[64] = {0};

            struct usbdevfs_ctrltransfer ctrl;
            std::memset(&ctrl, 0, sizeof(ctrl));
            ctrl.bRequestType = 0xA1;
            ctrl.bRequest = UAC_REQUEST_CODE_RANGE;
            ctrl.wValue = wValue;
            ctrl.wIndex = fuIndex;
            ctrl.wLength = sizeof(rangeBuf);
            ctrl.timeout = 100;
            ctrl.data = rangeBuf;

            int res = ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);
            if (res >= 8) {
                uint16_t numSubRanges = rangeBuf[0] | (rangeBuf[1] << 8);
                if (numSubRanges >= 1) {
                    int16_t rMin = static_cast<int16_t>(rangeBuf[2] | (rangeBuf[3] << 8));
                    int16_t rMax = static_cast<int16_t>(rangeBuf[4] | (rangeBuf[5] << 8));
                    int16_t rRes = static_cast<int16_t>(rangeBuf[6] | (rangeBuf[7] << 8));

                    if (rMax > rMin) {
                        volumeMin = rMin;
                        volumeMax = rMax;
                        volumeRes = (rRes > 0) ? rRes : 128;
                        hasHardwareVolume = true;
                        hardwareVolumeWorking = true;
                        foundRange = true;
                        LOGI("UAC2 DAC Hardware Volume Range probed on FU %d Ch %d: Min=%d (%.2f dB), Max=%d (%.2f dB), Res=%d (%.2f dB)",
                             volumeFeatureUnitId, ch, volumeMin, volumeMin / 256.0f,
                             volumeMax, volumeMax / 256.0f, volumeRes, volumeRes / 256.0f);
                        break;
                    }
                }
            }
        }
    }

    if (!foundRange) {
        for (uint8_t ch : chOrder) {
            uint16_t wValue = (static_cast<uint16_t>(UAC_FU_VOLUME_CONTROL) << 8) | ch;
            int16_t rMin = 0, rMax = 0, rRes = 0;

            struct usbdevfs_ctrltransfer ctrl;
            std::memset(&ctrl, 0, sizeof(ctrl));
            ctrl.bRequestType = 0xA1;
            ctrl.wValue = wValue;
            ctrl.wIndex = fuIndex;
            ctrl.wLength = 2;
            ctrl.timeout = 100;

            ctrl.bRequest = 0x82; // GET_MIN
            ctrl.data = &rMin;
            int resMin = ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);

            ctrl.bRequest = 0x83; // GET_MAX
            ctrl.data = &rMax;
            int resMax = ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);

            ctrl.bRequest = 0x84; // GET_RES
            ctrl.data = &rRes;
            int resRes = ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);

            if (resMin >= 2 && resMax >= 2 && rMax > rMin) {
                volumeMin = rMin;
                volumeMax = rMax;
                volumeRes = (resRes >= 2 && rRes > 0) ? rRes : 128;
                hasHardwareVolume = true;
                hardwareVolumeWorking = true;
                foundRange = true;
                LOGI("UAC1 DAC Hardware Volume Range probed on FU %d Ch %d: Min=%d (%.2f dB), Max=%d (%.2f dB), Res=%d (%.2f dB)",
                     volumeFeatureUnitId, ch, volumeMin, volumeMin / 256.0f,
                     volumeMax, volumeMax / 256.0f, volumeRes, volumeRes / 256.0f);
                break;
            }
        }
    }

    if (!foundRange) {
        LOGI("Hardware Volume Range probe unhandled by DAC; defaulting to -96..0 dB on FU %d", volumeFeatureUnitId);
        volumeMin = -96 * 256;
        volumeMax = 0;
        volumeRes = 128;
        hasHardwareVolume = true;
        hardwareVolumeWorking = true;
    }
}

void UsbAudioDriver::unmuteAllPlaybackFeatureUnitsLocked() {
    if (usbFd < 0) return;
    std::lock_guard<std::mutex> cLock(ctrlMutex);

    auto sendUnmute = [this](uint8_t fuId, uint8_t ch) -> int {
        uint8_t muteOff = 0;
        struct usbdevfs_ctrltransfer ctrl;
        std::memset(&ctrl, 0, sizeof(ctrl));
        ctrl.bRequestType = 0x21; // Host to Device | Class | Interface
        ctrl.bRequest = UAC_REQUEST_CODE_CUR;
        ctrl.wValue = (static_cast<uint16_t>(UAC_FU_MUTE_CONTROL) << 8) | ch;
        ctrl.wIndex = (static_cast<uint16_t>(fuId) << 8) | static_cast<uint16_t>(audioControlInterface);
        ctrl.wLength = 1;
        ctrl.timeout = 80;
        ctrl.data = &muteOff;
        return ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);
    };

    if (!playbackFeatureUnits.empty()) {
        for (const auto& fu : playbackFeatureUnits) {
            int r0 = -1, r1 = -1, r2 = -1;
            if (fu.hasMasterMute || !fu.hasChannelMute) {
                r0 = sendUnmute(fu.id, 0x00);
            }
            if (fu.hasChannelMute || r0 < 0) {
                r1 = sendUnmute(fu.id, 0x01);
                r2 = sendUnmute(fu.id, 0x02);
            }
            LOGI("Unmuted Playback Feature Unit %d (Ch0:%d Ch1:%d Ch2:%d)", fu.id, r0, r1, r2);
        }
    } else if (volumeFeatureUnitId > 0) {
        int r0 = sendUnmute(static_cast<uint8_t>(volumeFeatureUnitId), 0x00);
        int r1 = sendUnmute(static_cast<uint8_t>(volumeFeatureUnitId), 0x01);
        int r2 = sendUnmute(static_cast<uint8_t>(volumeFeatureUnitId), 0x02);
        LOGI("Unmuted Feature Unit %d (Ch0:%d Ch1:%d Ch2:%d)", volumeFeatureUnitId, r0, r1, r2);
    }
}

int UsbAudioDriver::findBestSupportedSampleRate(int requestedRate) const {
    if (supportedSampleRates.empty()) return requestedRate;
    if (isSampleRateSupported(requestedRate)) return requestedRate;

    // 1. Prefer highest supported exact integer sub-multiple (e.g. 384k -> 192k -> 96k -> 48k)
    int bestDivisor = 0;
    for (int r : supportedSampleRates) {
        if (r < requestedRate && (requestedRate % r == 0) && r > bestDivisor) {
            bestDivisor = r;
        }
    }
    if (bestDivisor > 0) return bestDivisor;

    // 2. Prefer lowest exact integer upsample multiple (e.g. 44.1k -> 88.2k)
    int bestMult = 0;
    for (int r : supportedSampleRates) {
        if (r > requestedRate && (r % requestedRate == 0)) {
            if (bestMult == 0 || r < bestMult) bestMult = r;
        }
    }
    if (bestMult > 0) return bestMult;

    // 3. Same clock family highest rate <= requestedRate
    bool req44Family = (requestedRate % 44100 == 0);
    int bestFamily = 0;
    for (int r : supportedSampleRates) {
        if ((r % 44100 == 0) == req44Family && r <= requestedRate && r > bestFamily) {
            bestFamily = r;
        }
    }
    if (bestFamily > 0) return bestFamily;

    // 4. Highest rate <= requestedRate, otherwise lowest supported rate
    int bestBelow = 0;
    for (int r : supportedSampleRates) {
        if (r <= requestedRate && r > bestBelow) bestBelow = r;
    }
    if (bestBelow > 0) return bestBelow;

    return supportedSampleRates.front();
}

void UsbAudioDriver::computeIsoTimingForAlt(int epInterval, int maxPkt, int& packetsPerSec, int& packetsPerUrb, int& numUrbs) const {
    int safeInterval = std::clamp(epInterval, 1, 16);
    bool isHighSpeed = false;

    if (cachedUsbSpeed == USB_SPEED_FULL) {
        isHighSpeed = false;
    } else if (cachedUsbSpeed >= USB_SPEED_HIGH) {
        isHighSpeed = true;
    } else {
        // Fallback when USBDEVFS_GET_SPEED is unavailable:
        // High-Speed ISO endpoints commonly have bInterval==4 (1ms) with UAC2 or maxPkt > 1023
        isHighSpeed = isClass2 || (maxPkt > 1023);
    }

    if (!isHighSpeed) {
        // USB 2.0 Spec Table 9-13: Full-Speed ISO period = 2^(bInterval - 1) ms
        int shift = std::clamp(safeInterval - 1, 0, 3);
        packetsPerSec = std::max(125, 1000 >> shift);
        if (packetsPerSec >= 1000) {
            packetsPerUrb = 4; // 4 ms/URB x 10 = 40 ms (40 TRBs)
            numUrbs = 10;
        } else {
            packetsPerUrb = 2;
            numUrbs = 8;
        }
    } else {
        // USB 2.0 High-Speed ISO period = 2^(bInterval - 1) microframes (125 us each)
        int shift = std::clamp(safeInterval - 1, 0, 5);
        packetsPerSec = std::max(250, 8000 >> shift);
        if (packetsPerSec >= 8000) {
            // 125 us/pkt: 16 pkts = 2 ms/URB (8-uframe XHCI aligned!) x 10 URBs = 20 ms (160 TRBs < 255 XHCI limit)
            packetsPerUrb = 16;
            numUrbs = 10;
        } else if (packetsPerSec >= 4000) {
            packetsPerUrb = 8; // 2 ms/URB x 12 = 24 ms (96 TRBs)
            numUrbs = 12;
        } else if (packetsPerSec >= 2000) {
            packetsPerUrb = 8; // 4 ms/URB x 8 = 32 ms (64 TRBs)
            numUrbs = 8;
        } else if (packetsPerSec >= 1000) {
            // bInterval == 4 (1 ms/pkt, VERY common on Realtek/KT02H20/CX31993!):
            // 4 pkts = 4 ms/URB x 10 URBs = 40 ms (40 TRBs — rock-solid, zero timeout risk!)
            packetsPerUrb = 4;
            numUrbs = 10;
        } else {
            packetsPerUrb = 2;
            numUrbs = 8;
        }
    }
    numUrbs = std::clamp(numUrbs, 4, MAX_RING_URBS);
}

void UsbAudioDriver::computeIsoTimingLocked(int& packetsPerSec, int& packetsPerUrb, int& numUrbs) const {
    computeIsoTimingForAlt(currentEpInterval, packetSize, packetsPerSec, packetsPerUrb, numUrbs);
}

bool UsbAudioDriver::selectClockSelectorForRate(int targetRate) {
    if (usbFd < 0 || !isClass2 || playbackClockEntityId <= 0) return false;

    for (const auto& sel : clockSelectors) {
        if (sel.id != static_cast<uint8_t>(playbackClockEntityId)) continue;
        if (sel.clockSources.size() <= 1) return false;

        for (size_t idx = 0; idx < sel.clockSources.size(); ++idx) {
            uint8_t pinCs = sel.clockSources[idx];
            std::vector<int> pinRates;
            if (querySampleRatesForClockId(pinCs, pinRates) &&
                std::find(pinRates.begin(), pinRates.end(), targetRate) != pinRates.end()) {
                uint8_t pinOneBased = static_cast<uint8_t>(idx + 1);
                struct usbdevfs_ctrltransfer ctrl;
                std::memset(&ctrl, 0, sizeof(ctrl));
                ctrl.bRequestType = 0x21;
                ctrl.bRequest = UAC_REQUEST_CODE_CUR;
                ctrl.wValue = (static_cast<uint16_t>(UAC2_CX_CLOCK_SELECTOR) << 8);
                ctrl.wIndex = (static_cast<uint16_t>(sel.id) << 8) | static_cast<uint16_t>(audioControlInterface);
                ctrl.wLength = 1;
                ctrl.timeout = 200;
                ctrl.data = &pinOneBased;

                std::lock_guard<std::mutex> cLock(ctrlMutex);
                int r = ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);
                if (r >= 0) {
                    clockSourceId = pinCs;
                    LOGI("Switched UAC2 Clock Selector %d to Pin %u -> Clock Source %d for %d Hz",
                         sel.id, pinOneBased, clockSourceId, targetRate);
                    return true;
                }
            }
        }
    }
    return false;
}

bool UsbAudioDriver::setAudioFormat(int sampleRate, int bitDepth, int channels, bool requestNativeDsd) {
    std::lock_guard<std::recursive_mutex> lock(usbMutex);
    int targetRate = findBestSupportedSampleRate(sampleRate);
    int targetChannels = (channels > 0) ? channels : 2;
    bool wantNativeDsd = requestNativeDsd && isNativeDsdSupported();

    // Avoid redundant USB hardware re-configuration when format already matches and not streaming
    if (formatConfigured && !isStreaming.load(std::memory_order_acquire) &&
        currentSampleRate == targetRate &&
        currentBitDepth == bitDepth &&
        currentChannels == targetChannels &&
        nativeDsdActive == wantNativeDsd) {
        LOGI("USB Audio format already locked (%d Hz / %d-bit / %d ch, nativeDsd=%d), skipping redundant reconfiguration",
             currentSampleRate, currentBitDepth, currentChannels, nativeDsdActive ? 1 : 0);
        return true;
    }

    currentSampleRate = targetRate;
    currentBitDepth = bitDepth;
    currentChannels = targetChannels;
    nativeDsdActive = false;

    LOGI("Configuring USB Audio format: req=%d Hz -> target=%d Hz, %d-bit, %d ch, nativeDsd=%d",
         sampleRate, targetRate, bitDepth, currentChannels, requestNativeDsd ? 1 : 0);

    currentSubslotSize = (bitDepth >= 24) ? 4 : 2;
    currentDacBitResolution = (bitDepth >= 24) ? 24 : 16;
    feedbackInEndpoint = 0;
    feedbackMaxPacketSize = isClass2 ? 4 : 3;
    currentAltHasFreqCtrl = true;

    const UsbAltSettingInfo* bestAlt = nullptr;

    if (wantNativeDsd) {
        for (const auto& alt : altSettings) {
            if (alt.isNativeDsd && alt.subslotSize == 4 && alt.endpointAddress != 0 && alt.channels == currentChannels) {
                bestAlt = &alt;
                nativeDsdActive = true;
                break;
            }
        }
        if (!nativeDsdActive) {
            LOGW("Native DSD requested but DAC has no matching stereo TYPE_I_RAW_DATA alt-setting; falling back to PCM/DoP");
        }
    }

    if (bestAlt == nullptr) {
        int bestScore = -100000;
        for (const auto& alt : altSettings) {
            if (alt.altSettingIndex == 0 || alt.endpointAddress == 0 || alt.isNativeDsd || !alt.isLinearPcm) continue;

            int score = 0;

            // 1. STRICT channel match priority (never pick 1ch mono or 6ch/8ch surround over 2ch stereo!)
            if (alt.channels == currentChannels) {
                score += 1000;
            } else {
                score -= 2000;
            }

            // 2. Packet bandwidth fit check: verify wMaxPacketSize can actually carry targetRate!
            int pps = 1000, ppu = 4, nu = 8;
            computeIsoTimingForAlt(alt.epInterval, alt.maxPacketSize, pps, ppu, nu);
            int subslot = (alt.subslotSize > 0) ? alt.subslotSize : 2;
            int maxFramesPerPkt = (targetRate + pps - 1) / pps + 1; // +1 frame margin for async rate skew
            int requiredPktBytes = maxFramesPerPkt * alt.channels * subslot;
            if (alt.maxPacketSize > 0 && alt.maxPacketSize < requiredPktBytes) {
                // Packet size is too small -> would truncate audio into robotic slow-motion!
                score -= 1500;
            } else {
                score += 300;
            }

            // 3. Explicit sample rate support (critical for UAC1 alt-settings)
            if (!alt.sampleRates.empty()) {
                bool supportsRate = (std::find(alt.sampleRates.begin(), alt.sampleRates.end(), targetRate) != alt.sampleRates.end());
                score += supportsRate ? 400 : -400;
            } else {
                score += 50;
            }

            // 4. Bit depth matching: exact match > higher lossless container > lower bit depth
            if (alt.bitResolution == bitDepth) {
                score += 120;
            } else if (alt.bitResolution > bitDepth) {
                score += 90 - (alt.bitResolution - bitDepth);
            } else {
                score -= (bitDepth - alt.bitResolution) * 8;
            }

            if (alt.feedbackEndpoint != 0) score += 15;
            if (alt.isAsyncOut) score += 10;

            if (score > bestScore) {
                bestScore = score;
                bestAlt = &alt;
            }
        }
    }

    if (bestAlt != nullptr) {
        audioStreamingInterface = bestAlt->interfaceNumber;
        streamingAltSetting = bestAlt->altSettingIndex;
        isocOutEndpoint = bestAlt->endpointAddress;
        feedbackInEndpoint = bestAlt->feedbackEndpoint;
        feedbackEpInterval = bestAlt->feedbackEpInterval;
        feedbackMaxPacketSize = bestAlt->feedbackMaxPacketSize;
        endpointIsIsochronous = bestAlt->isIsochronous;
        packetSize = bestAlt->maxPacketSize > 0 ? bestAlt->maxPacketSize : 1024;
        currentSubslotSize = bestAlt->subslotSize > 0 ? bestAlt->subslotSize : currentSubslotSize;
        currentDacBitResolution = bestAlt->bitResolution > 0 ? bestAlt->bitResolution : (currentSubslotSize * 8);
        currentEpInterval = bestAlt->epInterval > 0 ? bestAlt->epInterval : 1;
        currentAltHasFreqCtrl = bestAlt->hasSamplingFreqControl;

        // If selected UAC1 alt-setting doesn't support targetRate directly, pick best rate THAT alt supports!
        if (!bestAlt->sampleRates.empty() &&
            std::find(bestAlt->sampleRates.begin(), bestAlt->sampleRates.end(), targetRate) == bestAlt->sampleRates.end()) {
            int altBest = bestAlt->sampleRates.front();
            for (int r : bestAlt->sampleRates) {
                if (r <= targetRate && r > altBest) altBest = r;
            }
            LOGW("Selected UAC1 Alt %d lacks %d Hz; adapting targetRate to %d Hz",
                 streamingAltSetting, targetRate, altBest);
            targetRate = altBest;
            currentSampleRate = targetRate;
        }

        // Bandwidth safety clamp: if targetRate still exceeds wMaxPacketSize, step down to highest fitting rate
        int pps = 1000, ppu = 4, nu = 8;
        computeIsoTimingLocked(pps, ppu, nu);
        int frameBytes = currentChannels * currentSubslotSize;
        if (packetSize > 0 && frameBytes > 0) {
            int maxFramesPerPkt = packetSize / frameBytes;
            int maxBandwidthRate = maxFramesPerPkt * pps;
            if (targetRate > maxBandwidthRate && !supportedSampleRates.empty()) {
                int safeRate = 0;
                for (int r : supportedSampleRates) {
                    if (r <= maxBandwidthRate && r > safeRate) safeRate = r;
                }
                if (safeRate > 0 && safeRate != targetRate) {
                    LOGW("Rate %d Hz exceeds Alt %d wMaxPacketSize=%d (%d B/frame @ %d pkt/s -> max %d Hz); clamping to %d Hz",
                         targetRate, streamingAltSetting, packetSize, frameBytes, pps, maxBandwidthRate, safeRate);
                    targetRate = safeRate;
                    currentSampleRate = safeRate;
                }
            }
        }
    }

    isoPhaseFrac = 0.0;
    hasFeedbackLock = false;
    feedbackDisabled = false;
    feedbackErrorCount = 0;

    LOGI("Selected Playback Target: Iface %d, Alt %d (%s), EP 0x%02X (%s), FbEP 0x%02X, Subslot %dB (%d-bit), %d ch, MaxPkt %d, bInt %d",
         audioStreamingInterface, streamingAltSetting, nativeDsdActive ? "NATIVE_DSD" : "PCM",
         isocOutEndpoint, endpointIsIsochronous ? "ISO" : "BULK", feedbackInEndpoint,
         currentSubslotSize, currentDacBitResolution, currentChannels, packetSize, currentEpInterval);

    // Step 1: Switch to Alt 0 (Zero-Bandwidth) first
    if (usbFd >= 0 && audioStreamingInterface >= 0) {
        struct usbdevfs_setinterface setIntf;
        setIntf.interface = audioStreamingInterface;
        setIntf.altsetting = 0;
        ioctl(usbFd, USBDEVFS_SETINTERFACE, &setIntf);
    }

    // Step 2: For UAC 1.0 (or QUIRK_FLAG_SET_IFACE_FIRST DACs like Realtek/KT02H20/CX31993),
    // activate Alt N BEFORE setting sample rate so the endpoint/clock state machine accepts SET_CUR!
    bool ifaceFirst = !isClass2 || needsSetInterfaceBeforeClock(vid, pid);
    if (ifaceFirst && usbFd >= 0 && audioStreamingInterface >= 0) {
        struct usbdevfs_setinterface setIntf;
        setIntf.interface = audioStreamingInterface;
        setIntf.altsetting = streamingAltSetting;
        ioctl(usbFd, USBDEVFS_SETINTERFACE, &setIntf);
        usleep(5000);
    }

    if (isClass2) {
        selectClockSelectorForRate(targetRate);
    }

    bool rateOk = isClass2
        ? setSampleRateUAC2(targetRate, true)
        : setSampleRateUAC1(targetRate, currentAltHasFreqCtrl);

    if (!rateOk) {
        const int fallbackOrder44[] = {352800, 176400, 88200, 44100, 192000, 96000, 48000};
        const int fallbackOrder48[] = {384000, 192000, 96000, 48000, 176400, 88200, 44100};
        const int* order = (targetRate % 44100 == 0) ? fallbackOrder44 : fallbackOrder48;
        for (int i = 0; i < 7; ++i) {
            int cand = order[i];
            if (cand >= targetRate) continue;
            if (!supportedSampleRates.empty() && !isSampleRateSupported(cand)) continue;
            LOGW("DAC rejected %d Hz clock! Trying smart fallback %d Hz...", targetRate, cand);
            if (isClass2) selectClockSelectorForRate(cand);
            if (isClass2 ? setSampleRateUAC2(cand, true) : setSampleRateUAC1(cand, currentAltHasFreqCtrl)) {
                rateOk = true;
                break;
            }
        }
        if (!rateOk) {
            int lastResort = (targetRate % 44100 == 0) ? 44100 : 48000;
            if (isClass2) selectClockSelectorForRate(lastResort);
            if (isClass2 ? setSampleRateUAC2(lastResort, true) : setSampleRateUAC1(lastResort, currentAltHasFreqCtrl)) {
                rateOk = true;
            }
        }
    }

    // Revert to Alt 0 cleanly until startStreaming() begins pushing ISO packets
    if (ifaceFirst && usbFd >= 0 && audioStreamingInterface >= 0) {
        struct usbdevfs_setinterface setIntf;
        setIntf.interface = audioStreamingInterface;
        setIntf.altsetting = 0;
        ioctl(usbFd, USBDEVFS_SETINTERFACE, &setIntf);
    }

    feedbackSampleRate = static_cast<double>(currentSampleRate);
    quantizer.setSampleRate(currentSampleRate);
    formatConfigured = true;

    LOGI("USB Audio format locked: actualClock=%d Hz (req=%d Hz), %d-bit (subslot=%dB), %d ch",
         currentSampleRate, sampleRate, currentDacBitResolution, currentSubslotSize, currentChannels);
    return true;
}

bool UsbAudioDriver::setSampleRateUAC2(int sampleRate, bool verifyWithGetCur) {
    if (usbFd < 0) return false;

    struct usbdevfs_ctrltransfer ctrl;
    std::memset(&ctrl, 0, sizeof(ctrl));
    uint32_t rate = static_cast<uint32_t>(sampleRate);

    ctrl.bRequestType = 0x21; // Host to Device | Class | Interface
    ctrl.bRequest = UAC_REQUEST_CODE_CUR;
    ctrl.wValue = (UAC2_CS_CONTROL_SAM_FREQ << 8);
    ctrl.wIndex = (static_cast<uint16_t>(clockSourceId) << 8) | static_cast<uint16_t>(audioControlInterface);
    ctrl.wLength = 4;
    ctrl.timeout = 250;
    ctrl.data = &rate;

    int res = -1;
    {
        std::lock_guard<std::mutex> cLock(ctrlMutex);
        res = ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);
        if (res < 0) {
            std::vector<uint8_t> fallbackIds = clockSourceIds;
            const uint8_t commonIds[] = {1, 0x29, 0x10, 2, 4};
            for (uint8_t id : commonIds) {
                if (std::find(fallbackIds.begin(), fallbackIds.end(), id) == fallbackIds.end()) {
                    fallbackIds.push_back(id);
                }
            }
            for (uint8_t id : fallbackIds) {
                if (id == clockSourceId) continue;
                ctrl.wIndex = (static_cast<uint16_t>(id) << 8) | static_cast<uint16_t>(audioControlInterface);
                res = ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);
                if (res >= 0) {
                    clockSourceId = id;
                    LOGI("UAC2 sample rate accepted on fallback Clock Source ID %d", id);
                    break;
                }
            }
        }
    }

    if (res >= 0) {
        LOGI("UAC2 DAC SET_CUR sent for %d Hz (Clock ID %d)", sampleRate, clockSourceId);
        // Allow hardware PLL brief settling time BEFORE querying GET_CUR (fixes Realtek/KT02H20 stale reads!)
        usleep(6000);

        currentSampleRate = sampleRate;
        if (verifyWithGetCur) {
            uint32_t activeClock = 0;
            struct usbdevfs_ctrltransfer getCtrl;
            std::memset(&getCtrl, 0, sizeof(getCtrl));
            getCtrl.bRequestType = 0xA1;
            getCtrl.bRequest = UAC_REQUEST_CODE_CUR;
            getCtrl.wValue = (UAC2_CS_CONTROL_SAM_FREQ << 8);
            getCtrl.wIndex = (static_cast<uint16_t>(clockSourceId) << 8) | static_cast<uint16_t>(audioControlInterface);
            getCtrl.wLength = 4;
            getCtrl.timeout = 200;
            getCtrl.data = &activeClock;

            int getRes = -1;
            {
                std::lock_guard<std::mutex> cLock(ctrlMutex);
                getRes = ioctl(usbFd, USBDEVFS_CONTROL, &getCtrl);
            }
            if (getRes >= 4 && isSaneSampleRate(static_cast<int>(activeClock))) {
                LOGI("UAC2 DAC GET_CUR verified hardware clock frequency: %u Hz", activeClock);
                currentSampleRate = static_cast<int>(activeClock);
            } else if (getRes >= 0) {
                LOGW("UAC2 DAC GET_CUR returned non-standard clock (%u Hz, res=%d); keeping %d Hz",
                     activeClock, getRes, sampleRate);
            }
        }
        usleep(4000);
        return true;
    }

    LOGW("UAC2 sample rate control transfer failed for %d Hz (Clock ID %d): %d (%s)",
         sampleRate, clockSourceId, res, strerror(errno));
    return false;
}

bool UsbAudioDriver::setSampleRateUAC1(int sampleRate, bool hasFreqCtrl) {
    if (usbFd < 0) return false;

    if (!hasFreqCtrl) {
        LOGI("UAC1 EP 0x%02X has fixed sample rate (no Sampling Freq Control bit); keeping %d Hz",
             isocOutEndpoint, sampleRate);
        currentSampleRate = sampleRate;
        return true;
    }

    struct usbdevfs_ctrltransfer ctrl;
    std::memset(&ctrl, 0, sizeof(ctrl));
    uint8_t rateBytes[3];
    rateBytes[0] = static_cast<uint8_t>(sampleRate & 0xFF);
    rateBytes[1] = static_cast<uint8_t>((sampleRate >> 8) & 0xFF);
    rateBytes[2] = static_cast<uint8_t>((sampleRate >> 16) & 0xFF);

    ctrl.bRequestType = 0x22; // Host to Device | Class | Endpoint
    ctrl.bRequest = UAC_REQUEST_CODE_CUR;
    ctrl.wValue = (0x01 << 8);
    ctrl.wIndex = isocOutEndpoint;
    ctrl.wLength = 3;
    ctrl.timeout = 250;
    ctrl.data = rateBytes;

    int res = -1;
    {
        std::lock_guard<std::mutex> cLock(ctrlMutex);
        res = ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);
    }
    if (res < 0) {
        LOGW("UAC1 sample rate SET_CUR failed for %d Hz on EP 0x%02X: %d (%s)",
             sampleRate, isocOutEndpoint, res, strerror(errno));
        return false;
    }

    usleep(5000);
    currentSampleRate = sampleRate;

    uint8_t readBytes[3] = {0, 0, 0};
    struct usbdevfs_ctrltransfer getCtrl;
    std::memset(&getCtrl, 0, sizeof(getCtrl));
    getCtrl.bRequestType = 0xA2;
    getCtrl.bRequest = UAC_REQUEST_CODE_CUR;
    getCtrl.wValue = (0x01 << 8);
    getCtrl.wIndex = isocOutEndpoint;
    getCtrl.wLength = 3;
    getCtrl.timeout = 200;
    getCtrl.data = readBytes;

    int getRes = -1;
    {
        std::lock_guard<std::mutex> cLock(ctrlMutex);
        getRes = ioctl(usbFd, USBDEVFS_CONTROL, &getCtrl);
    }
    if (getRes >= 3) {
        int readRate = readBytes[0] | (readBytes[1] << 8) | (readBytes[2] << 16);
        if (isSaneSampleRate(readRate)) {
            LOGI("UAC1 DAC GET_CUR verified hardware rate: %d Hz", readRate);
            currentSampleRate = readRate;
        }
    }

    LOGI("UAC1 DAC sample rate locked to %d Hz", currentSampleRate);
    return true;
}

void UsbAudioDriver::ensureUrbRingAllocated(int numUrbs) {
    constexpr int MAX_PACKETS_PER_URB = 64;
    constexpr size_t URB_DATA_CAPACITY = 65536;
    const size_t urbStructSize = sizeof(struct usbdevfs_urb) +
                                 MAX_PACKETS_PER_URB * sizeof(struct usbdevfs_iso_packet_desc);

    if (static_cast<int>(urbRing.size()) < numUrbs) {
        size_t oldSize = urbRing.size();
        urbRing.resize(static_cast<size_t>(numUrbs));
        for (size_t i = oldSize; i < urbRing.size(); ++i) {
            urbRing[i].urbStorage.assign(urbStructSize, 0);
            urbRing[i].dataBuffer.assign(URB_DATA_CAPACITY, 0);
            urbRing[i].inFlight = false;
        }
    }
}

bool UsbAudioDriver::startStreaming() {
    std::lock_guard<std::recursive_mutex> lock(usbMutex);
    if (!isDeviceOpen.load(std::memory_order_acquire) || usbFd < 0) return false;
    if (isStreaming.load(std::memory_order_acquire)) return true;

    fatalError.store(false, std::memory_order_release);
    consecutiveSubmitErrors = 0;
    residualFramesBuffer.clear();
    residualReadOffset = 0;
    quantizer.reset();
    isoErrorLogCounter = 0;
    feedbackDisabled = false;
    feedbackErrorCount = 0;

    // Drain any stale completions from kernel before incrementing generation
    {
        struct usbdevfs_urb* stale = nullptr;
        while (ioctl(usbFd, USBDEVFS_REAPURBNDELAY, &stale) == 0 && stale != nullptr) {
            stale = nullptr;
        }
    }

    int packetsPerSec = 8000;
    int packetsPerUrb = 16;
    int numUrbs = 10;
    computeIsoTimingLocked(packetsPerSec, packetsPerUrb, numUrbs);
    activeNumUrbs = numUrbs;
    ensureUrbRingAllocated(MAX_RING_URBS);
    for (auto& slot : urbRing) {
        slot.inFlight = false;
    }
    feedbackUrb.inFlight = false;
    urbRingIndex = 0;
    streamGeneration++;
    if ((streamGeneration & 0x00FFFFFFULL) == 0) streamGeneration++;

    // Activate streaming Alternate Setting N with retry
    struct usbdevfs_setinterface setIntf;
    setIntf.interface = audioStreamingInterface;
    setIntf.altsetting = streamingAltSetting;

    int res = -1;
    int lastErrno = 0;
    for (int attempt = 0; attempt < 3; ++attempt) {
        res = ioctl(usbFd, USBDEVFS_SETINTERFACE, &setIntf);
        if (res >= 0) break;
        lastErrno = errno;
        LOGW("SETINTERFACE alt %d on iface %d attempt %d failed: %s (errno %d)",
             streamingAltSetting, audioStreamingInterface, attempt + 1, strerror(lastErrno), lastErrno);
        if (lastErrno == ENODEV || lastErrno == ESHUTDOWN || lastErrno == EBADF) {
            fatalError.store(true, std::memory_order_release);
            return false;
        }
        usleep(5000);
    }

    if (res < 0) {
        LOGE("Failed to set alternate setting %d on interface %d: %s (errno %d)",
             streamingAltSetting, audioStreamingInterface, strerror(lastErrno), lastErrno);
        if (lastErrno == ENODEV || lastErrno == ESHUTDOWN || lastErrno == EBADF) {
            fatalError.store(true, std::memory_order_release);
        }
        return false;
    }

    LOGI("Audio Streaming Alt %d activated on Iface %d (%s, %d pkt/s, %d pkts/URB x %d URBs, gen=%llu)",
         streamingAltSetting, audioStreamingInterface, nativeDsdActive ? "NATIVE_DSD" : "PCM",
         packetsPerSec, packetsPerUrb, activeNumUrbs, static_cast<unsigned long long>(streamGeneration));

    usleep(8000);

    // CRITICAL QUIRK FIX (Realtek ALC5686/4050, KT02H20, CX31993, & ALL UAC1 DACs!):
    // Many DACs require SET_CUR(SampleRate) AFTER SET_INTERFACE(Alt N), or reset their clock on Alt N activation!
    if (!isClass2) {
        setSampleRateUAC1(currentSampleRate, currentAltHasFreqCtrl);
    } else if (needsSetInterfaceBeforeClock(vid, pid)) {
        selectClockSelectorForRate(currentSampleRate);
        setSampleRateUAC2(currentSampleRate, true);
    } else {
        // Verify clock wasn't reset by SET_INTERFACE(Alt N); re-lock if drifted
        uint32_t activeClock = 0;
        struct usbdevfs_ctrltransfer getCtrl;
        std::memset(&getCtrl, 0, sizeof(getCtrl));
        getCtrl.bRequestType = 0xA1;
        getCtrl.bRequest = UAC_REQUEST_CODE_CUR;
        getCtrl.wValue = (UAC2_CS_CONTROL_SAM_FREQ << 8);
        getCtrl.wIndex = (static_cast<uint16_t>(clockSourceId) << 8) | static_cast<uint16_t>(audioControlInterface);
        getCtrl.wLength = 4;
        getCtrl.timeout = 150;
        getCtrl.data = &activeClock;
        int getRes = -1;
        {
            std::lock_guard<std::mutex> cLock(ctrlMutex);
            getRes = ioctl(usbFd, USBDEVFS_CONTROL, &getCtrl);
        }
        if (getRes >= 4 && isSaneSampleRate(static_cast<int>(activeClock)) &&
            static_cast<int>(activeClock) != currentSampleRate) {
            LOGW("DAC clock reset to %u Hz on Alt %d activation (expected %d Hz); re-locking clock!",
                 activeClock, streamingAltSetting, currentSampleRate);
            setSampleRateUAC2(currentSampleRate, true);
        }
    }

    quantizer.setSampleRate(currentSampleRate);
    isoPhaseFrac = 0.0;
    hasFeedbackLock = false;
    feedbackSampleRate = static_cast<double>(currentSampleRate);

    // Explicitly unmute ALL playback Feature Units & apply hardware volume BEFORE audio starts!
    unmuteAllPlaybackFeatureUnitsLocked();
    unmuteHardware();

    // Prime DAC FIFO with 3 silent URBs at EXACT fractional sample-rate cadence (keeps Adaptive/Sync PLL locked!)
    if (endpointIsIsochronous && !urbRing.empty()) {
        int bytesPerSample = currentSubslotSize > 0 ? currentSubslotSize : ((currentBitDepth >= 24) ? 4 : 2);
        int channels = currentChannels > 0 ? currentChannels : 2;
        int frameBytes = channels * bytesPerSample;
        double framesPerPacketExact = static_cast<double>(currentSampleRate) / static_cast<double>(packetsPerSec);
        int warmupPackets = std::min(packetsPerUrb, 32);
        uint8_t silenceByte = nativeDsdActive ? 0x69 : 0x00;

        for (int w = 0; w < 3 && w < activeNumUrbs; ++w) {
            auto& slot = urbRing[urbRingIndex];
            int pktLens[32];
            int totLen = 0;
            for (int p = 0; p < warmupPackets; ++p) {
                isoPhaseFrac += framesPerPacketExact;
                int f = static_cast<int>(isoPhaseFrac);
                isoPhaseFrac -= static_cast<double>(f);
                if (f <= 0) f = 1;
                int pl = f * frameBytes;
                if (packetSize > 0 && pl > packetSize) {
                    pl = (packetSize / frameBytes) * frameBytes;
                    if (pl < frameBytes) pl = frameBytes;
                }
                pktLens[p] = pl;
                totLen += pl;
            }

            if (slot.dataBuffer.size() < static_cast<size_t>(totLen)) {
                slot.dataBuffer.resize(static_cast<size_t>(totLen) * 2, silenceByte);
            }
            std::memset(slot.dataBuffer.data(), silenceByte, totLen);

            size_t requiredUrbSize = sizeof(struct usbdevfs_urb) +
                                     static_cast<size_t>(warmupPackets) * sizeof(struct usbdevfs_iso_packet_desc);
            if (slot.urbStorage.size() < requiredUrbSize) {
                slot.urbStorage.resize(requiredUrbSize, 0);
            }

            struct usbdevfs_urb* urb = reinterpret_cast<struct usbdevfs_urb*>(slot.urbStorage.data());
            std::memset(urb, 0, requiredUrbSize);
            urb->type = USBDEVFS_URB_TYPE_ISO;
            urb->endpoint = isocOutEndpoint;
            urb->flags = USBDEVFS_URB_ISO_ASAP;
            urb->buffer = slot.dataBuffer.data();
            urb->buffer_length = totLen;
            urb->number_of_packets = warmupPackets;
            urb->usercontext = makeUrbTag(streamGeneration, urbRingIndex);

            for (int p = 0; p < warmupPackets; ++p) {
                urb->iso_frame_desc[p].length = pktLens[p];
            }

            if (ioctl(usbFd, USBDEVFS_SUBMITURB, urb) >= 0) {
                slot.inFlight = true;
                urbRingIndex = (urbRingIndex + 1) % static_cast<size_t>(activeNumUrbs);
            } else if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF) {
                fatalError.store(true, std::memory_order_release);
                return false;
            }
        }
    }

    isStreaming.store(true, std::memory_order_release);

    if (endpointIsIsochronous && feedbackInEndpoint != 0) {
        submitFeedbackUrbLocked();
    }

    return true;
}

void UsbAudioDriver::submitFeedbackUrbLocked() {
    if (usbFd < 0 || feedbackInEndpoint == 0 || !isStreaming.load(std::memory_order_acquire) || feedbackDisabled) return;
    if (feedbackUrb.inFlight) return;

    constexpr int FB_PKTS = 1;
    size_t reqSize = sizeof(struct usbdevfs_urb) + FB_PKTS * sizeof(struct usbdevfs_iso_packet_desc);
    if (feedbackUrb.urbStorage.size() < reqSize) {
        feedbackUrb.urbStorage.assign(reqSize, 0);
    }
    if (feedbackUrb.dataBuffer.size() < 8) {
        feedbackUrb.dataBuffer.assign(8, 0);
    }
    std::memset(feedbackUrb.dataBuffer.data(), 0, 8);

    // Exact feedback payload size: 3 bytes on Full-Speed (10.14), 4 bytes on High-Speed UAC2 (16.16)
    int fbLen = (cachedUsbSpeed == USB_SPEED_FULL) ? 3 : std::clamp(feedbackMaxPacketSize, 3, 4);
    if (!isClass2) fbLen = 3;

    struct usbdevfs_urb* urb = reinterpret_cast<struct usbdevfs_urb*>(feedbackUrb.urbStorage.data());
    std::memset(urb, 0, reqSize);
    urb->type = USBDEVFS_URB_TYPE_ISO;
    urb->endpoint = feedbackInEndpoint;
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->buffer = feedbackUrb.dataBuffer.data();
    urb->buffer_length = fbLen;
    urb->number_of_packets = FB_PKTS;
    urb->usercontext = makeUrbTag(streamGeneration, FEEDBACK_SLOT_MARKER);
    urb->iso_frame_desc[0].length = fbLen;

    if (ioctl(usbFd, USBDEVFS_SUBMITURB, urb) >= 0) {
        feedbackUrb.inFlight = true;
    } else {
        if (++feedbackErrorCount >= 8) {
            LOGW("Disabling Async Feedback EP 0x%02X after %d submit errors (%s); using nominal DAC clock",
                 feedbackInEndpoint, feedbackErrorCount, strerror(errno));
            feedbackDisabled = true;
        }
    }
}

void UsbAudioDriver::handleFeedbackCompletion(struct usbdevfs_urb* urb) {
    feedbackUrb.inFlight = false;
    if (!urb || !isStreaming.load(std::memory_order_acquire) || urb->number_of_packets < 1) return;

    int pktStatus = urb->iso_frame_desc[0].status;
    int actualLen = urb->iso_frame_desc[0].actual_length;

    if (pktStatus == 0 && actualLen >= 3) {
        feedbackErrorCount = 0;
        const uint8_t* b = feedbackUrb.dataBuffer.data();
        double measuredRate = 0.0;
        if (actualLen >= 4) {
            uint32_t raw = static_cast<uint32_t>(b[0]) |
                           (static_cast<uint32_t>(b[1]) << 8) |
                           (static_cast<uint32_t>(b[2]) << 16) |
                           (static_cast<uint32_t>(b[3]) << 24);
            double framesPerMicroframe = static_cast<double>(raw) / 65536.0;
            measuredRate = framesPerMicroframe * 8000.0;
        } else {
            uint32_t raw = static_cast<uint32_t>(b[0]) |
                           (static_cast<uint32_t>(b[1]) << 8) |
                           (static_cast<uint32_t>(b[2]) << 16);
            double framesPerMs = static_cast<double>(raw) / 16384.0;
            measuredRate = framesPerMs * 1000.0;
        }

        double nominal = static_cast<double>(currentSampleRate);
        if (measuredRate > nominal * 0.985 && measuredRate < nominal * 1.015) {
            if (!hasFeedbackLock) {
                feedbackSampleRate = measuredRate;
                hasFeedbackLock = true;
                LOGI("Async USB Feedback Clock Locked: %.2f Hz (nominal: %d Hz)", measuredRate, currentSampleRate);
            } else {
                feedbackSampleRate = feedbackSampleRate * 0.90 + measuredRate * 0.10;
            }
        }
    } else {
        if (++feedbackErrorCount >= 16) {
            LOGW("Disabling Async Feedback EP 0x%02X after %d failed/empty feedback reads (status=%d, len=%d); using nominal clock",
                 feedbackInEndpoint, feedbackErrorCount, pktStatus, actualLen);
            feedbackDisabled = true;
            hasFeedbackLock = false;
            feedbackSampleRate = static_cast<double>(currentSampleRate);
            return;
        }
    }

    if (isStreaming.load(std::memory_order_acquire) && isDeviceOpen.load(std::memory_order_acquire) &&
        feedbackInEndpoint != 0 && !feedbackDisabled) {
        submitFeedbackUrbLocked();
    }
}

void UsbAudioDriver::reapUrbs(bool block) {
    if (usbFd < 0 || urbRing.empty()) return;

    const uint64_t activeGen = (streamGeneration & 0x00FFFFFFULL);

    auto markReaped = [this, activeGen](struct usbdevfs_urb* urb) {
        if (!urb) return;
        uint64_t gen = extractUrbGen(urb->usercontext);
        size_t slotIdx = extractUrbSlot(urb->usercontext);

        // Ignore any zombie URB from a prior stream generation (ZERO use-after-free possible!)
        if (gen != activeGen) {
            return;
        }
        if (slotIdx == FEEDBACK_SLOT_MARKER) {
            handleFeedbackCompletion(urb);
            return;
        }
        if (slotIdx < urbRing.size()) {
            urbRing[slotIdx].inFlight = false;
            if (urb->error_count > 0 || urb->status != 0) {
                if ((++isoErrorLogCounter % 32) == 1) {
                    LOGW("USB ISO URB slot %zu completed with errors (status=%d, error_count=%d, totalErrs=%u)",
                         slotIdx, urb->status, urb->error_count, isoErrorLogCounter);
                }
            }
        }
    };

    auto drainNonBlocking = [&]() -> bool {
        struct usbdevfs_urb* reaped = nullptr;
        while (true) {
            int r = ioctl(usbFd, USBDEVFS_REAPURBNDELAY, &reaped);
            if (r == 0 && reaped != nullptr) {
                markReaped(reaped);
                reaped = nullptr;
                continue;
            }
            if (r < 0 && (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF)) {
                LOGW("USB device disconnected during non-blocking reap (errno=%d: %s)", errno, strerror(errno));
                fatalError.store(true, std::memory_order_release);
                isStreaming.store(false, std::memory_order_release);
                return false;
            }
            break;
        }
        return true;
    };

    if (!drainNonBlocking()) return;

    if (block && isStreaming.load(std::memory_order_acquire) &&
        isDeviceOpen.load(std::memory_order_acquire) && urbRing[urbRingIndex].inFlight) {
        int pps = 8000, ppu = 16, nu = 10;
        computeIsoTimingLocked(pps, ppu, nu);
        int ringDurationMs = std::max(20, (ppu * nu * 1000) / std::max(1, pps));
        int timeoutBudgetMs = std::max(220, ringDurationMs * 3);

        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutBudgetMs);
        while (urbRing[urbRingIndex].inFlight &&
               isStreaming.load(std::memory_order_acquire) &&
               isDeviceOpen.load(std::memory_order_acquire)) {
            auto now = std::chrono::steady_clock::now();
            if (now >= deadline) break;
            int waitMs = static_cast<int>(
                std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count());
            if (waitMs < 1) waitMs = 1;
            if (waitMs > 20) waitMs = 20;

            struct pollfd pfd;
            pfd.fd = usbFd;
            pfd.events = POLLOUT;
            pfd.revents = 0;

            int pr = poll(&pfd, 1, waitMs);
            if (pr < 0) {
                if (errno == EINTR) continue;
                LOGW("poll() on USB FD failed (errno=%d: %s)", errno, strerror(errno));
                fatalError.store(true, std::memory_order_release);
                isStreaming.store(false, std::memory_order_release);
                return;
            }
            if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
                LOGW("poll() reported USB disconnect/error (revents=0x%x)", pfd.revents);
                fatalError.store(true, std::memory_order_release);
                isStreaming.store(false, std::memory_order_release);
                return;
            }
            if (!drainNonBlocking()) return;
        }

        if (urbRing[urbRingIndex].inFlight && usbFd >= 0) {
            struct usbdevfs_urb* targetUrb =
                reinterpret_cast<struct usbdevfs_urb*>(urbRing[urbRingIndex].urbStorage.data());
            int dRes = ioctl(usbFd, USBDEVFS_DISCARDURB, targetUrb);
            if (dRes < 0 && (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF)) {
                fatalError.store(true, std::memory_order_release);
                isStreaming.store(false, std::memory_order_release);
                return;
            }
            const auto reapDeadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(60);
            while (urbRing[urbRingIndex].inFlight && std::chrono::steady_clock::now() < reapDeadline) {
                if (!drainNonBlocking()) return;
                if (!urbRing[urbRingIndex].inFlight) break;
                struct pollfd pfd{usbFd, POLLOUT, 0};
                poll(&pfd, 1, 5);
            }
            consecutiveSubmitErrors++;
            LOGW("USB URB slot %zu stalled >%dms and was discarded (stillInFlight=%d, consecutiveErrors=%d)",
                 urbRingIndex, timeoutBudgetMs, urbRing[urbRingIndex].inFlight ? 1 : 0, consecutiveSubmitErrors);
            if (consecutiveSubmitErrors >= 4) {
                LOGE("USB DAC stalled %d times consecutively, signaling fatal USB error", consecutiveSubmitErrors);
                fatalError.store(true, std::memory_order_release);
                isStreaming.store(false, std::memory_order_release);
            }
        }
    }
}

void UsbAudioDriver::stopStreaming() {
    std::lock_guard<std::recursive_mutex> lock(usbMutex);
    if (!isStreaming.load(std::memory_order_acquire)) return;
    isStreaming.store(false, std::memory_order_release);
    residualFramesBuffer.clear();
    residualReadOffset = 0;

    if (usbFd >= 0) {
        // 1. Asynchronously discard all in-flight URBs (feedback + audio ring)
        if (feedbackUrb.inFlight && !feedbackUrb.urbStorage.empty()) {
            struct usbdevfs_urb* fbUrb = reinterpret_cast<struct usbdevfs_urb*>(feedbackUrb.urbStorage.data());
            ioctl(usbFd, USBDEVFS_DISCARDURB, fbUrb);
        }
        for (auto& slot : urbRing) {
            if (slot.inFlight && !slot.urbStorage.empty()) {
                struct usbdevfs_urb* urb = reinterpret_cast<struct usbdevfs_urb*>(slot.urbStorage.data());
                ioctl(usbFd, USBDEVFS_DISCARDURB, urb);
            }
        }

        // 2. Revert streaming interface to Alt 0 FIRST — forces kernel XHCI to synchronously flush
        //    any remaining endpoint URBs into the usbdevfs completion queue!
        struct usbdevfs_setinterface setIntf;
        setIntf.interface = audioStreamingInterface;
        setIntf.altsetting = 0;
        ioctl(usbFd, USBDEVFS_SETINTERFACE, &setIntf);

        // 3. Reap EVERY SINGLE in-flight URB cleanly before ever releasing or reusing DMA memory!
        const uint64_t activeGen = (streamGeneration & 0x00FFFFFFULL);
        auto anyStillInFlight = [&]() -> bool {
            if (feedbackUrb.inFlight) return true;
            for (const auto& s : urbRing) {
                if (s.inFlight) return true;
            }
            return false;
        };

        const auto drainDeadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(250);
        while (anyStillInFlight() && std::chrono::steady_clock::now() < drainDeadline) {
            struct usbdevfs_urb* reaped = nullptr;
            bool reapedAny = false;
            while (ioctl(usbFd, USBDEVFS_REAPURBNDELAY, &reaped) == 0 && reaped != nullptr) {
                reapedAny = true;
                if (extractUrbGen(reaped->usercontext) == activeGen) {
                    size_t idx = extractUrbSlot(reaped->usercontext);
                    if (idx == FEEDBACK_SLOT_MARKER) {
                        feedbackUrb.inFlight = false;
                    } else if (idx < urbRing.size()) {
                        urbRing[idx].inFlight = false;
                    }
                }
                reaped = nullptr;
            }
            if (!anyStillInFlight()) break;
            if (!reapedAny) {
                struct pollfd pfd{usbFd, POLLOUT, 0};
                int pr = poll(&pfd, 1, 10);
                if (pr < 0 && errno != EINTR) break;
                if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) break;
            }
        }

        // Final non-blocking sweep
        struct usbdevfs_urb* tail = nullptr;
        while (ioctl(usbFd, USBDEVFS_REAPURBNDELAY, &tail) == 0 && tail != nullptr) {
            tail = nullptr;
        }

        feedbackUrb.inFlight = false;
        hasFeedbackLock = false;
        isoPhaseFrac = 0.0;
        for (auto& slot : urbRing) {
            slot.inFlight = false;
        }
        // Advance streamGeneration so even a hyper-delayed completion can NEVER alias a new stream!
        streamGeneration++;
        if ((streamGeneration & 0x00FFFFFFULL) == 0) streamGeneration++;

        LOGI("Stopped USB Audio streaming cleanly (all URBs reaped, Iface %d -> Alt 0)", audioStreamingInterface);
    }
}

void UsbAudioDriver::unmuteHardware() {
    if (usbFd < 0 || !hasHardwareVolume || volumeFeatureUnitId <= 0) return;
    std::lock_guard<std::mutex> cLock(ctrlMutex);
    setHardwareVolumeLocked(hardwareVolume);
}

int UsbAudioDriver::writeInt32FramesBitPerfect(const int32_t* intPcm, int frameCount, int sourceBitDepth) {
    if (!isStreaming.load(std::memory_order_acquire) || usbFd < 0 || !intPcm || frameCount <= 0) return 0;

    int channels = currentChannels > 0 ? currentChannels : 2;
    int bytesPerSample = currentSubslotSize > 0 ? currentSubslotSize : ((currentBitDepth >= 24) ? 4 : 2);
    int totalSamples = frameCount * channels;
    size_t totalBytes = static_cast<size_t>(totalSamples * bytesPerSample);

    if (pcmConversionBuffer.size() < totalBytes) {
        pcmConversionBuffer.resize(totalBytes * 2);
    }

    uint8_t* outPtr = pcmConversionBuffer.data();

    if (hasHardwareVolume && hardwareVolume <= 0.0001f) {
        std::memset(outPtr, nativeDsdActive ? 0x69 : 0x00, totalBytes);
        return writeFrames(outPtr, frameCount);
    }

    // Native DSD_U32_BE / DSD_U32_LE direct packed bitstream (zero PCM alteration!)
    if (nativeDsdActive && bytesPerSample == 4) {
        for (int i = 0; i < totalSamples; ++i) {
            uint32_t u = static_cast<uint32_t>(intPcm[i]);
            if (nativeDsdLittleEndian) {
                outPtr[i * 4 + 0] = static_cast<uint8_t>(u & 0xFF);
                outPtr[i * 4 + 1] = static_cast<uint8_t>((u >> 8) & 0xFF);
                outPtr[i * 4 + 2] = static_cast<uint8_t>((u >> 16) & 0xFF);
                outPtr[i * 4 + 3] = static_cast<uint8_t>((u >> 24) & 0xFF);
            } else {
                outPtr[i * 4 + 0] = static_cast<uint8_t>((u >> 24) & 0xFF);
                outPtr[i * 4 + 1] = static_cast<uint8_t>((u >> 16) & 0xFF);
                outPtr[i * 4 + 2] = static_cast<uint8_t>((u >> 8) & 0xFF);
                outPtr[i * 4 + 3] = static_cast<uint8_t>(u & 0xFF);
            }
        }
        return writeFrames(outPtr, frameCount);
    }

    if (bytesPerSample == 2) {
        int16_t* pcm16 = reinterpret_cast<int16_t*>(outPtr);
        bool needsDownDither = (sourceBitDepth > 16) && ditherEnabled.load(std::memory_order_acquire);
        if (needsDownDither) {
            for (int i = 0; i < totalSamples; ++i) {
                pcm16[i] = quantizer.quantizeInt32To16(intPcm[i], i % channels, true);
            }
        } else {
            for (int i = 0; i < totalSamples; ++i) {
                pcm16[i] = static_cast<int16_t>(intPcm[i] >> 16);
            }
        }
    } else if (bytesPerSample == 3) {
        for (int i = 0; i < totalSamples; ++i) {
            uint32_t u = static_cast<uint32_t>(intPcm[i]);
            outPtr[i * 3 + 0] = static_cast<uint8_t>((u >> 8) & 0xFF);
            outPtr[i * 3 + 1] = static_cast<uint8_t>((u >> 16) & 0xFF);
            outPtr[i * 3 + 2] = static_cast<uint8_t>((u >> 24) & 0xFF);
        }
    } else {
        std::memcpy(outPtr, intPcm, totalBytes);
    }

    return writeFrames(outPtr, frameCount);
}

int UsbAudioDriver::writeDoubleFramesBitPerfect(const double* doublePcm, int frameCount) {
    if (!isStreaming.load(std::memory_order_acquire) || usbFd < 0 || !doublePcm || frameCount <= 0) return 0;

    int channels = currentChannels > 0 ? currentChannels : 2;
    int bytesPerSample = currentSubslotSize > 0 ? currentSubslotSize : ((currentBitDepth >= 24) ? 4 : 2);
    int totalSamples = frameCount * channels;
    size_t totalBytes = static_cast<size_t>(totalSamples * bytesPerSample);

    if (pcmConversionBuffer.size() < totalBytes) {
        pcmConversionBuffer.resize(totalBytes * 2);
    }

    uint8_t* outPtr = pcmConversionBuffer.data();

    if (hasHardwareVolume && hardwareVolume <= 0.0001f) {
        std::memset(outPtr, 0, totalBytes);
        return writeFrames(outPtr, frameCount);
    }

    const bool useDither = ditherEnabled.load(std::memory_order_acquire);

    if (bytesPerSample == 2) {
        int16_t* pcm16 = reinterpret_cast<int16_t*>(outPtr);
        for (int i = 0; i < totalSamples; ++i) {
            pcm16[i] = quantizer.quantize16(doublePcm[i], i % channels, useDither, true);
        }
    } else if (bytesPerSample == 3) {
        for (int i = 0; i < totalSamples; ++i) {
            int32_t val = quantizer.quantize24(doublePcm[i], i % channels, useDither);
            outPtr[i * 3 + 0] = static_cast<uint8_t>(val & 0xFF);
            outPtr[i * 3 + 1] = static_cast<uint8_t>((val >> 8) & 0xFF);
            outPtr[i * 3 + 2] = static_cast<uint8_t>((val >> 16) & 0xFF);
        }
    } else {
        int32_t* pcm32 = reinterpret_cast<int32_t*>(outPtr);
        if (currentDacBitResolution <= 24 && useDither) {
            for (int i = 0; i < totalSamples; ++i) {
                int32_t q24 = quantizer.quantize24(doublePcm[i], i % channels, true);
                pcm32[i] = static_cast<int32_t>(static_cast<uint32_t>(q24) << 8);
            }
        } else {
            for (int i = 0; i < totalSamples; ++i) {
                pcm32[i] = quantizer.quantize32(doublePcm[i]);
            }
        }
    }

    return writeFrames(outPtr, frameCount);
}

int UsbAudioDriver::writeFloatFramesBitPerfect(const float* floatPcm, int frameCount) {
    if (!isStreaming.load(std::memory_order_acquire) || usbFd < 0 || !floatPcm || frameCount <= 0) return 0;
    int channels = currentChannels > 0 ? currentChannels : 2;
    size_t totalSamples = static_cast<size_t>(frameCount) * static_cast<size_t>(channels);
    if (floatToDoubleScratch.size() < totalSamples) {
        floatToDoubleScratch.resize(totalSamples);
    }
    for (size_t i = 0; i < totalSamples; ++i) {
        floatToDoubleScratch[i] = static_cast<double>(floatPcm[i]);
    }
    return writeDoubleFramesBitPerfect(floatToDoubleScratch.data(), frameCount);
}

int UsbAudioDriver::writeFrames(const void* audioData, int frameCount) {
    std::lock_guard<std::recursive_mutex> lock(usbMutex);
    if (!isStreaming.load(std::memory_order_acquire) || usbFd < 0 || !audioData || frameCount <= 0 || urbRing.empty()) return 0;

    int bytesPerSample = currentSubslotSize > 0 ? currentSubslotSize : ((currentBitDepth >= 24) ? 4 : 2);
    int channels = currentChannels > 0 ? currentChannels : 2;
    int frameBytes = channels * bytesPerSample;
    size_t inBytes = static_cast<size_t>(frameCount * frameBytes);

    // Compact staging buffer lazily (amortized zero-memmove)
    if (residualReadOffset >= residualFramesBuffer.size()) {
        residualFramesBuffer.clear();
        residualReadOffset = 0;
    } else if (residualReadOffset >= 32768) {
        size_t rem = residualFramesBuffer.size() - residualReadOffset;
        std::memmove(residualFramesBuffer.data(), residualFramesBuffer.data() + residualReadOffset, rem);
        residualFramesBuffer.resize(rem);
        residualReadOffset = 0;
    }

    const uint8_t* inPtr = reinterpret_cast<const uint8_t*>(audioData);
    residualFramesBuffer.insert(residualFramesBuffer.end(), inPtr, inPtr + inBytes);

    constexpr size_t MAX_RESIDUAL_BYTES = 262144;
    size_t unreadBytes = residualFramesBuffer.size() - residualReadOffset;
    if (unreadBytes > MAX_RESIDUAL_BYTES) {
        size_t excess = unreadBytes - MAX_RESIDUAL_BYTES;
        size_t alignedExcess = (excess / frameBytes) * frameBytes;
        if (alignedExcess > 0 && alignedExcess < unreadBytes) {
            residualReadOffset += alignedExcess;
        }
    }

    if (endpointIsIsochronous) {
        int packetsPerSec = 8000;
        int packetsPerUrb = 16;
        int numUrbs = activeNumUrbs;
        computeIsoTimingLocked(packetsPerSec, packetsPerUrb, numUrbs);

        while (isStreaming.load(std::memory_order_acquire) && usbFd >= 0) {
            reapUrbs(false);

            double activeRate = (hasFeedbackLock && !feedbackDisabled)
                ? feedbackSampleRate
                : static_cast<double>(currentSampleRate);
            double framesPerPacketExact = activeRate / static_cast<double>(packetsPerSec);
            double tempFrac = isoPhaseFrac;
            constexpr int MAX_PKTS = 32;
            int numPkts = std::min(packetsPerUrb, MAX_PKTS);
            int packetLengths[MAX_PKTS];
            int bytesNeededThisUrb = 0;

            for (int p = 0; p < numPkts; ++p) {
                tempFrac += framesPerPacketExact;
                int framesForPkt = static_cast<int>(tempFrac);
                tempFrac -= static_cast<double>(framesForPkt);

                if (framesForPkt <= 0) framesForPkt = 1;
                int pktLen = framesForPkt * frameBytes;
                if (packetSize > 0 && pktLen > packetSize) {
                    pktLen = (packetSize / frameBytes) * frameBytes;
                    if (pktLen < frameBytes) pktLen = frameBytes;
                }

                packetLengths[p] = pktLen;
                bytesNeededThisUrb += pktLen;
            }

            size_t availBytes = residualFramesBuffer.size() - residualReadOffset;
            if (availBytes < static_cast<size_t>(bytesNeededThisUrb)) {
                break;
            }

            auto& slot = urbRing[urbRingIndex];
            if (slot.inFlight) {
                reapUrbs(true);
                if (slot.inFlight) {
                    break;
                }
            }

            if (slot.dataBuffer.size() < static_cast<size_t>(bytesNeededThisUrb)) {
                slot.dataBuffer.resize(static_cast<size_t>(bytesNeededThisUrb) * 2);
            }
            std::memcpy(slot.dataBuffer.data(), residualFramesBuffer.data() + residualReadOffset, bytesNeededThisUrb);

            size_t requiredUrbSize = sizeof(struct usbdevfs_urb) +
                                     static_cast<size_t>(numPkts) * sizeof(struct usbdevfs_iso_packet_desc);
            if (slot.urbStorage.size() < requiredUrbSize) {
                slot.urbStorage.resize(requiredUrbSize, 0);
            }

            struct usbdevfs_urb* urb = reinterpret_cast<struct usbdevfs_urb*>(slot.urbStorage.data());
            std::memset(urb, 0, requiredUrbSize);
            urb->type = USBDEVFS_URB_TYPE_ISO;
            urb->endpoint = isocOutEndpoint;
            urb->flags = USBDEVFS_URB_ISO_ASAP;
            urb->buffer = slot.dataBuffer.data();
            urb->buffer_length = bytesNeededThisUrb;
            urb->number_of_packets = numPkts;
            urb->usercontext = makeUrbTag(streamGeneration, urbRingIndex);

            for (int i = 0; i < numPkts; ++i) {
                urb->iso_frame_desc[i].length = packetLengths[i];
            }

            int res = ioctl(usbFd, USBDEVFS_SUBMITURB, urb);
            if (res >= 0) {
                residualReadOffset += static_cast<size_t>(bytesNeededThisUrb);
                isoPhaseFrac = tempFrac;
                slot.inFlight = true;
                urbRingIndex = (urbRingIndex + 1) % static_cast<size_t>(activeNumUrbs);
                consecutiveSubmitErrors = 0;
            } else {
                int err = errno;
                LOGW("USBDEVFS_SUBMITURB failed: %d (%s), EP: 0x%02X, bytes: %d, pkts: %d",
                     res, strerror(err), isocOutEndpoint, bytesNeededThisUrb, numPkts);
                if (err == ENODEV || err == ESHUTDOWN || err == EBADF || err == ENOENT) {
                    fatalError.store(true, std::memory_order_release);
                    isStreaming.store(false, std::memory_order_release);
                } else {
                    consecutiveSubmitErrors++;
                    if (consecutiveSubmitErrors >= 6) {
                        fatalError.store(true, std::memory_order_release);
                        isStreaming.store(false, std::memory_order_release);
                    }
                }
                break;
            }
        }
        reapUrbs(false);
        return frameCount;
    } else {
        size_t availBytes = residualFramesBuffer.size() - residualReadOffset;
        if (availBytes >= inBytes) {
            struct usbdevfs_bulktransfer bulk;
            bulk.ep = isocOutEndpoint;
            bulk.len = inBytes;
            bulk.timeout = 500;
            bulk.data = residualFramesBuffer.data() + residualReadOffset;
            int res = ioctl(usbFd, USBDEVFS_BULK, &bulk);
            if (res >= 0) {
                residualReadOffset += inBytes;
                consecutiveSubmitErrors = 0;
                return frameCount;
            } else if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF) {
                fatalError.store(true, std::memory_order_release);
                isStreaming.store(false, std::memory_order_release);
            }
        }
    }

    return frameCount;
}

bool UsbAudioDriver::setHardwareVolume(float volume) {
    // Uses ctrlMutex ONLY — never blocks ISO audio streaming on usbMutex!
    std::lock_guard<std::mutex> cLock(ctrlMutex);
    return setHardwareVolumeLocked(volume);
}

void UsbAudioDriver::setHardwareVolumeLimit(float maxLimit) {
    std::lock_guard<std::mutex> cLock(ctrlMutex);
    float clamped = std::clamp(maxLimit, 0.20f, 1.0f);
    if (std::abs(hardwareVolumeLimit - clamped) < 1e-4f) return;
    hardwareVolumeLimit = clamped;
    if (hardwareVolume > hardwareVolumeLimit && isDeviceOpen.load(std::memory_order_acquire)) {
        setHardwareVolumeLocked(hardwareVolumeLimit);
    }
}

void UsbAudioDriver::setHardwareVolumeCurve(int curve) {
    std::lock_guard<std::mutex> cLock(ctrlMutex);
    int clamped = std::clamp(curve, 0, 2);
    if (hardwareVolumeCurve == clamped) return;
    hardwareVolumeCurve = clamped;
    if (isDeviceOpen.load(std::memory_order_acquire) && hasHardwareVolume) {
        setHardwareVolumeLocked(hardwareVolume);
    }
}

void UsbAudioDriver::setHardwareBalance(float balance) {
    std::lock_guard<std::mutex> cLock(ctrlMutex);
    float clamped = std::clamp(balance, -1.0f, 1.0f);
    if (std::abs(hardwareBalance - clamped) < 1e-4f) return;
    hardwareBalance = clamped;
    if (isDeviceOpen.load(std::memory_order_acquire) && hasHardwareVolume) {
        setHardwareVolumeLocked(hardwareVolume);
    }
}

void UsbAudioDriver::setForceVolumeSync(bool enable) {
    std::lock_guard<std::mutex> cLock(ctrlMutex);
    if (forceVolumeSync == enable) return;
    forceVolumeSync = enable;
    if (isDeviceOpen.load(std::memory_order_acquire) && hasHardwareVolume) {
        setHardwareVolumeLocked(hardwareVolume);
    }
}

bool UsbAudioDriver::setHardwareVolumeLocked(float volume) {
    hardwareVolume = std::clamp(volume, 0.0f, hardwareVolumeLimit);

    if (isDeviceOpen.load(std::memory_order_acquire) && usbFd >= 0 && hasHardwareVolume && volumeFeatureUnitId > 0) {
        uint16_t fuIndex = (static_cast<uint16_t>(volumeFeatureUnitId) << 8) | static_cast<uint16_t>(audioControlInterface);
        int16_t rawL = volumeMin;
        int16_t rawR = volumeMin;

        auto quantizeRaw = [this](int32_t rawCalc) -> int16_t {
            if (volumeRes > 0) {
                int32_t steps = (rawCalc - volumeMin + (volumeRes / 2)) / volumeRes;
                rawCalc = volumeMin + steps * volumeRes;
            }
            return static_cast<int16_t>(std::clamp<int32_t>(rawCalc, volumeMin, volumeMax));
        };

        if (hardwareVolume <= 0.0001f) {
            rawL = volumeMin;
            rawR = volumeMin;
        } else {
            double v = std::clamp(static_cast<double>(hardwareVolume), 0.0, 1.0);
            double mapped = v;
            if (hardwareVolumeCurve == 1) {
                mapped = std::pow(v, 0.65);
            } else if (hardwareVolumeCurve == 2) {
                mapped = std::pow(v, 1.5);
            }
            int32_t span = static_cast<int32_t>(volumeMax) - static_cast<int32_t>(volumeMin);
            int32_t baseRaw = static_cast<int32_t>(volumeMin) + static_cast<int32_t>(std::llround(mapped * span));

            int32_t trimRaw = static_cast<int32_t>(std::llround(std::abs(static_cast<double>(hardwareBalance)) * 24.0 * 256.0));
            int32_t calcL = baseRaw - ((hardwareBalance > 0.001f) ? trimRaw : 0);
            int32_t calcR = baseRaw - ((hardwareBalance < -0.001f) ? trimRaw : 0);
            rawL = quantizeRaw(calcL);
            rawR = quantizeRaw(calcR);
        }

        auto sendVol = [this, fuIndex](uint8_t ch, int16_t val) -> int {
            struct usbdevfs_ctrltransfer ctrl;
            std::memset(&ctrl, 0, sizeof(ctrl));
            ctrl.bRequestType = 0x21;
            ctrl.bRequest = UAC_REQUEST_CODE_CUR;
            ctrl.wIndex = fuIndex;
            ctrl.wLength = 2;
            ctrl.timeout = 50;
            ctrl.wValue = (static_cast<uint16_t>(UAC_FU_VOLUME_CONTROL) << 8) | ch;
            ctrl.data = &val;
            return ioctl(usbFd, USBDEVFS_CONTROL, &ctrl);
        };

        int r0 = -1, r1 = -1, r2 = -1;
        // Send Master (Ch 0) whenever declared by descriptor (critical for Master-only DACs like KT02H20!)
        if (activeVolumeFu.hasMasterVol || forceVolumeSync) {
            int16_t avgRaw = static_cast<int16_t>((static_cast<int32_t>(rawL) + static_cast<int32_t>(rawR)) / 2);
            r0 = sendVol(0x00, avgRaw);
        }
        if (activeVolumeFu.hasChannelVol || r0 < 0) {
            r1 = sendVol(0x01, rawL);
            r2 = sendVol(0x02, rawR);
        }
        if (r0 < 0 && r1 < 0 && r2 < 0) {
            int16_t avgRaw = static_cast<int16_t>((static_cast<int32_t>(rawL) + static_cast<int32_t>(rawR)) / 2);
            r0 = sendVol(0x00, avgRaw);
        }

        stereoHardwareVolumeSupported = (r1 >= 0 && r2 >= 0);
        hardwareVolumeWorking = (r0 >= 0 || r1 >= 0 || r2 >= 0);
        LOGI("Hardware Volume FU %d set to %.2f (curve=%d, bal=%.2f, rawL=%d, rawR=%d) -> Ch0:%d Ch1:%d Ch2:%d (working:%d)",
             volumeFeatureUnitId, hardwareVolume, hardwareVolumeCurve, hardwareBalance, rawL, rawR,
             r0, r1, r2, hardwareVolumeWorking ? 1 : 0);
    } else {
        hardwareVolumeWorking = false;
        stereoHardwareVolumeSupported = false;
    }

    return true;
}

bool UsbAudioDriver::isSampleRateSupported(int rate) const {
    for (int r : supportedSampleRates) {
        if (r == rate) return true;
    }
    return false;
}
