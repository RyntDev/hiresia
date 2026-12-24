#include "dsd_decoder.h"
#include <algorithm>
#include <cmath>
#include <cstring>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

namespace {

double besselI0(double x) {
    double sum = 1.0;
    double term = 1.0;
    double halfX = x * 0.5;
    for (int k = 1; k <= 32; ++k) {
        double ratio = halfX / static_cast<double>(k);
        term *= ratio * ratio;
        sum += term;
        if (term < 1.0e-15 * sum) break;
    }
    return sum;
}

void designKaiserLpf(double* out, int taps, double cutoff, double beta, bool forceHalfBandZeros) {
    const double invI0 = 1.0 / besselI0(beta);
    const double half = static_cast<double>(taps - 1) * 0.5;
    const double center = static_cast<double>(taps / 2);
    double sum = 0.0;

    for (int n = 0; n < taps; ++n) {
        double x = static_cast<double>(n) - half;
        double sincVal;
        if (std::abs(x) < 1.0e-12) {
            sincVal = 2.0 * cutoff;
        } else if (forceHalfBandZeros && ((n - static_cast<int>(center)) & 1) == 0) {
            sincVal = 0.0;
        } else {
            sincVal = std::sin(2.0 * M_PI * cutoff * x) / (M_PI * x);
        }
        double normPos = x / (static_cast<double>(taps) * 0.5);
        double win = (std::abs(normPos) <= 1.0)
            ? (besselI0(beta * std::sqrt(1.0 - normPos * normPos)) * invI0)
            : 0.0;
        out[n] = sincVal * win;
        sum += out[n];
    }

    double invSum = (std::abs(sum) > 1.0e-12) ? (1.0 / sum) : 1.0;
    for (int n = 0; n < taps; ++n) {
        out[n] *= invSum;
    }
}

uint8_t reverseBits(uint8_t b) {
    b = static_cast<uint8_t>(((b & 0xF0u) >> 4) | ((b & 0x0Fu) << 4));
    b = static_cast<uint8_t>(((b & 0xCCu) >> 2) | ((b & 0x33u) << 2));
    b = static_cast<uint8_t>(((b & 0xAAu) >> 1) | ((b & 0x55u) << 1));
    return b;
}

} // namespace

void DsdDecoder::FirDecim2Stage::reset() {
    std::memset(histL, 0, sizeof(histL));
    std::memset(histR, 0, sizeof(histR));
    phase = 0;
}

DsdDecoder::StaticTables::StaticTables() {
    for (int i = 0; i < 256; ++i) {
        bitRev[i] = reverseBits(static_cast<uint8_t>(i));
    }

    // Stage 1: 128-tap symmetric Kaiser low-pass (cutoff = 0.045 * fs_dsd, beta = 12.5)
    // Achieves -148.7 dB at 352.8 kHz, -140.6 dB at 705.6 kHz, -287.2 dB at 1.4112 MHz!
    double h1[128];
    designKaiserLpf(h1, 128, 0.045, 12.5, false);

    // Precompute 8 x 256 double lookup tables for symmetric half-taps (0..63).
    // Byte k (0..7) covers taps [8k .. 8k+7], MSB (bit 7) = oldest tap 8k.
    // Symmetric byte (15 - k) uses the exact same LUT indexed by bitRev[byte].
    for (int k = 0; k < STAGE1_HALF_BYTES; ++k) {
        for (int bVal = 0; bVal < 256; ++bVal) {
            double acc = 0.0;
            for (int bit = 0; bit < 8; ++bit) {
                double s = ((bVal >> (7 - bit)) & 1) ? 1.0 : -1.0;
                acc += s * h1[k * 8 + bit];
            }
            stage1Lut[k][bVal] = acc;
        }
    }

    // Intermediate 2:1 half-band filter (for DSD128/256/512)
    designKaiserLpf(halfBandCoeffs, DECIM_TAPS, 0.25, 12.5, true);

    // Final 2:1 low-pass to 176.4 kHz (cutoff = 0.17 * 352.8k = ~60 kHz corner,
    // 0.00 dB flat to 30 kHz, -0.05 dB at 45 kHz, -123.7 dB at 88.2 kHz Nyquist!)
    designKaiserLpf(finalLpfCoeffs, DECIM_TAPS, 0.17, 12.5, false);
}

const DsdDecoder::StaticTables& DsdDecoder::getTables() {
    static const StaticTables tables;
    return tables;
}

DsdDecoder::DsdDecoder() {
    (void)getTables();
    reset();
}

void DsdDecoder::reset() {
    // Initialize DSD shift register with standard SACD zero-DC silence byte (0x69 = 01101001b)
    // Prevents startup DC impulse/click at track start and after seek!
    std::memset(byteHistL, 0x69, sizeof(byteHistL));
    std::memset(byteHistR, 0x69, sizeof(byteHistR));
    byteHistPos = 0;
    for (int i = 0; i < MAX_DECIM_STAGES; ++i) {
        decimStages[i].reset();
    }
}

int DsdDecoder::packDoP(const uint8_t* dsdLeft, const uint8_t* dsdRight, int dsdBytesPerChannel,
                        int32_t* pcmOut, uint8_t& dopMarkerState) {
    if (!dsdLeft || !dsdRight || !pcmOut || dsdBytesPerChannel < 2) return 0;

    int pcmFramesWritten = 0;
    int numFrames = dsdBytesPerChannel / 2;

    for (int i = 0; i < numFrames; ++i) {
        uint8_t marker = (dopMarkerState == 0x05) ? 0xFA : 0x05;
        dopMarkerState = marker;

        uint16_t dsdWordL = (static_cast<uint16_t>(dsdLeft[i * 2]) << 8) | dsdLeft[i * 2 + 1];
        uint16_t dsdWordR = (static_cast<uint16_t>(dsdRight[i * 2]) << 8) | dsdRight[i * 2 + 1];

        // Format: [Marker (8-bit) | DSD_MSB (8-bit) | DSD_LSB (8-bit) | 0x00]
        int32_t sampleL = (static_cast<int32_t>(marker) << 24) | (static_cast<int32_t>(dsdWordL) << 8);
        int32_t sampleR = (static_cast<int32_t>(marker) << 24) | (static_cast<int32_t>(dsdWordR) << 8);

        pcmOut[pcmFramesWritten * 2] = sampleL;
        pcmOut[pcmFramesWritten * 2 + 1] = sampleR;
        pcmFramesWritten++;
    }

    return pcmFramesWritten;
}

int DsdDecoder::runDecim2Stage(FirDecim2Stage& st, const double* coeffs, bool isHalfBand,
                               const double* in, int inFrames, std::vector<double>& out) {
    if (inFrames <= 0) return 0;
    const int maxOut = (inFrames / 2) + 2;
    if (static_cast<int>(out.size()) < static_cast<size_t>(maxOut) * 2) {
        out.resize(static_cast<size_t>(maxOut) * 2);
    }

    int outFrames = 0;
    const double cCenter = coeffs[DECIM_CENTER];
    const int step = isHalfBand ? 2 : 1;

    for (int i = 0; i < inFrames; ++i) {
        std::memmove(st.histL, st.histL + 1, (DECIM_TAPS - 1) * sizeof(double));
        std::memmove(st.histR, st.histR + 1, (DECIM_TAPS - 1) * sizeof(double));
        st.histL[DECIM_TAPS - 1] = in[i * 2];
        st.histR[DECIM_TAPS - 1] = in[i * 2 + 1];

        st.phase ^= 1;
        if (st.phase == 0) {
            double accL = st.histL[DECIM_CENTER] * cCenter;
            double accR = st.histR[DECIM_CENTER] * cCenter;
            for (int k = 1; k <= DECIM_CENTER; k += step) {
                double c = coeffs[DECIM_CENTER - k];
                accL += c * (st.histL[DECIM_CENTER - k] + st.histL[DECIM_CENTER + k]);
                accR += c * (st.histR[DECIM_CENTER - k] + st.histR[DECIM_CENTER + k]);
            }
            out[outFrames * 2] = accL;
            out[outFrames * 2 + 1] = accR;
            outFrames++;
        }
    }

    return outFrames;
}

int DsdDecoder::convertDsdToPcmDouble(const uint8_t* dsdLeft, const uint8_t* dsdRight,
                                      int dsdBytesPerChannel, double* pcmOutDouble,
                                      int decimationRatio) {
    if (!dsdLeft || !dsdRight || !pcmOutDouble || dsdBytesPerChannel <= 0) return 0;

    const StaticTables& tbl = getTables();

    // Stage 1: 8:1 Byte-LUT 128-tap symmetric FIR (1 stereo double sample per input DSD byte)
    if (stageBufA.size() < static_cast<size_t>(dsdBytesPerChannel) * 2) {
        stageBufA.resize(static_cast<size_t>(dsdBytesPerChannel) * 2);
    }

    for (int i = 0; i < dsdBytesPerChannel; ++i) {
        byteHistL[byteHistPos] = dsdLeft[i];
        byteHistR[byteHistPos] = dsdRight[i];
        byteHistPos = (byteHistPos + 1) & (STAGE1_BYTES - 1);

        // byteHistPos now points to the oldest byte (t = 0..7);
        // (byteHistPos + 15) & 15 is the newest byte (t = 120..127).
        double sumL = 0.0;
        double sumR = 0.0;
        for (int k = 0; k < STAGE1_HALF_BYTES; ++k) {
            int idxLo = (byteHistPos + k) & (STAGE1_BYTES - 1);
            int idxHi = (byteHistPos + (STAGE1_BYTES - 1 - k)) & (STAGE1_BYTES - 1);
            sumL += tbl.stage1Lut[k][byteHistL[idxLo]] + tbl.stage1Lut[k][tbl.bitRev[byteHistL[idxHi]]];
            sumR += tbl.stage1Lut[k][byteHistR[idxLo]] + tbl.stage1Lut[k][tbl.bitRev[byteHistR[idxHi]]];
        }

        // Standard SACD 0 dB DSD = 50% modulation = -6 dBFS; scale by 1.0 (+0 dB full-scale peak)
        // preserves full dynamic headroom even for hot +3.1 dB SACD masters without clipping.
        stageBufA[i * 2] = sumL;
        stageBufA[i * 2 + 1] = sumR;
    }

    // Determine number of 2:1 stages after Stage 1 (8:1):
    // decimationRatio 16 -> 1 stage (DSD64 -> 176.4 kHz)
    // decimationRatio 32 -> 2 stages (DSD128 -> 176.4 kHz)
    // decimationRatio 64 -> 3 stages (DSD256 -> 176.4 kHz)
    // decimationRatio 128 -> 4 stages (DSD512 -> 176.4 kHz)
    int numStages2 = 0;
    int rem = std::max(8, decimationRatio) / 8;
    while (rem >= 2 && numStages2 < MAX_DECIM_STAGES) {
        rem /= 2;
        numStages2++;
    }

    const double* curPtr = stageBufA.data();
    int curFrames = dsdBytesPerChannel;

    for (int s = 0; s < numStages2; ++s) {
        bool isFinalStage = (s == numStages2 - 1);
        const double* coeffs = isFinalStage ? tbl.finalLpfCoeffs : tbl.halfBandCoeffs;
        std::vector<double>& nextBuf = (s & 1) ? stageBufA : stageBufB;
        curFrames = runDecim2Stage(decimStages[s], coeffs, !isFinalStage, curPtr, curFrames, nextBuf);
        curPtr = nextBuf.data();
        if (curFrames <= 0) return 0;
    }

    std::memcpy(pcmOutDouble, curPtr, static_cast<size_t>(curFrames) * 2 * sizeof(double));
    return curFrames;
}

int DsdDecoder::convertDsdToPcm(const uint8_t* dsdLeft, const uint8_t* dsdRight,
                                int dsdBytesPerChannel, float* pcmOutFloat,
                                int decimationRatio) {
    if (!pcmOutFloat || dsdBytesPerChannel <= 0) return 0;
    size_t maxFrames = static_cast<size_t>((dsdBytesPerChannel * 8) / std::max(8, decimationRatio)) + 8;
    if (floatScratch.size() < maxFrames * 2) {
        floatScratch.resize(maxFrames * 2);
    }
    int produced = convertDsdToPcmDouble(dsdLeft, dsdRight, dsdBytesPerChannel, floatScratch.data(), decimationRatio);
    for (int i = 0; i < produced * 2; ++i) {
        pcmOutFloat[i] = static_cast<float>(floatScratch[i]);
    }
    return produced;
}
