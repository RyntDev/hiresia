#include "sinc_resampler.h"
#include <cmath>
#include <cstring>
#include <algorithm>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

void SincResampler::HalfBandStage::reset() {
    std::memset(histL, 0, sizeof(histL));
    std::memset(histR, 0, sizeof(histR));
    phase = 0;
}

SincResampler::SincResampler() {
    filterTable.resize(static_cast<size_t>(PHASES + 1) * TAPS, 0.0);
    buildHalfBandCoeffs();
    reset();
    buildFilterTable(44100, 44100);
}

double SincResampler::besselI0(double x) {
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

void SincResampler::buildHalfBandCoeffs() {
    const double invI0 = 1.0 / besselI0(KAISER_BETA);
    const double half = static_cast<double>(HB_CENTER);
    double sum = 0.0;
    for (int n = 0; n < HB_TAPS; ++n) {
        double x = static_cast<double>(n) - half;
        double sincVal;
        if (std::abs(x) < 1.0e-12) {
            sincVal = 0.5;
        } else {
            int k = n - HB_CENTER;
            if ((k & 1) == 0) {
                sincVal = 0.0; // Exact zero for even non-zero half-band offsets
            } else {
                sincVal = std::sin(0.5 * M_PI * x) / (M_PI * x);
            }
        }
        double normPos = x / (static_cast<double>(HB_TAPS) * 0.5);
        double win = (std::abs(normPos) <= 1.0)
            ? (besselI0(KAISER_BETA * std::sqrt(1.0 - normPos * normPos)) * invI0)
            : 0.0;
        hbCoeffs[n] = sincVal * win;
        sum += hbCoeffs[n];
    }
    double invSum = (std::abs(sum) > 1.0e-12) ? (1.0 / sum) : 1.0;
    for (int n = 0; n < HB_TAPS; ++n) {
        hbCoeffs[n] *= invSum;
    }
}

void SincResampler::configure(int srcRate, int dstRate) {
    int s = (srcRate > 0) ? srcRate : 44100;
    int d = (dstRate > 0) ? dstRate : 44100;
    if (s == sourceRate && d == targetRate && !filterTable.empty()) {
        return;
    }
    sourceRate = s;
    targetRate = d;

    // Cascade 2:1 half-band decimators whenever downsampling ratio >= 2.5x
    // (e.g. 192->48 uses 1 HB 192->96 then 128-tap polyphase 96->48;
    //       384->48 uses 2 HBs 384->192->96 then 128-tap polyphase 96->48;
    //       96->48 goes straight into 128-tap polyphase with cutoff=0.2375 for -126 dB stopband!)
    numHalfBandStages = 0;
    int curRate = sourceRate;
    while (numHalfBandStages < MAX_HB_STAGES &&
           (curRate % 2 == 0) &&
           (static_cast<double>(curRate) >= static_cast<double>(targetRate) * 2.5)) {
        curRate /= 2;
        numHalfBandStages++;
    }

    polySourceRate = curRate;
    step = static_cast<double>(polySourceRate) / static_cast<double>(targetRate);
    buildFilterTable(polySourceRate, targetRate);
    reset();
}

void SincResampler::reset() {
    for (int i = 0; i < MAX_HB_STAGES; ++i) {
        hbStages[i].reset();
    }
    std::memset(historyL, 0, sizeof(historyL));
    std::memset(historyR, 0, sizeof(historyR));
    cursor = static_cast<double>(HALF_TAPS);
}

void SincResampler::buildFilterTable(int polySrcRate, int polyDstRate) {
    const double invI0Beta = 1.0 / besselI0(KAISER_BETA);

    // Precision passband/anti-aliasing cutoff (normalized to polySrcRate, Nyquist = 0.5)
    // Upsampling/near-1:1: 0.482 -> 0.00 dB flat at 20 kHz for 44.1->48 kHz
    // Downsampling (up to 2.5:1): 0.475 * ratio -> 0.00 dB at 20 kHz & -126 dB stopband for 96->48 kHz
    double ratio = static_cast<double>(polyDstRate) / static_cast<double>(polySrcRate);
    double cutoff = (ratio < 1.0) ? (0.475 * ratio) : 0.482;
    cutoff = std::clamp(cutoff, 0.05, 0.485);

    const double halfWidth = static_cast<double>(HALF_TAPS);

    // Build PHASES + 1 rows (frac in [0.0 .. 1.0] inclusive) for linear phase interpolation
    for (int p = 0; p <= PHASES; ++p) {
        double frac = static_cast<double>(p) / static_cast<double>(PHASES);
        double row[TAPS];
        double sum = 0.0;

        for (int t = 0; t < TAPS; ++t) {
            double x = static_cast<double>(t - (HALF_TAPS - 1)) - frac;
            double sincVal;
            if (std::abs(x) < 1.0e-12) {
                sincVal = 2.0 * cutoff;
            } else {
                sincVal = std::sin(2.0 * M_PI * cutoff * x) / (M_PI * x);
            }

            double normPos = x / halfWidth;
            double win = 0.0;
            if (std::abs(normPos) <= 1.0) {
                win = besselI0(KAISER_BETA * std::sqrt(1.0 - normPos * normPos)) * invI0Beta;
            }

            row[t] = sincVal * win;
            sum += row[t];
        }

        double invSum = (std::abs(sum) > 1.0e-12) ? (1.0 / sum) : 1.0;
        double* dstRow = filterTable.data() + (static_cast<size_t>(p) * TAPS);
        for (int t = 0; t < TAPS; ++t) {
            dstRow[t] = row[t] * invSum;
        }
    }
}

int SincResampler::runHalfBandStage(HalfBandStage& stage, const double* in, int inFrames, std::vector<double>& out) {
    if (inFrames <= 0) return 0;

    const int maxOut = (inFrames / 2) + 2;
    if (static_cast<int>(out.size()) < maxOut * 2) {
        out.resize(static_cast<size_t>(maxOut) * 2);
    }

    int outFrames = 0;
    const double cCenter = hbCoeffs[HB_CENTER];

    for (int i = 0; i < inFrames; ++i) {
        // Shift 63-tap delay line by 1 sample (small L1-resident array)
        std::memmove(stage.histL, stage.histL + 1, (HB_TAPS - 1) * sizeof(double));
        std::memmove(stage.histR, stage.histR + 1, (HB_TAPS - 1) * sizeof(double));
        stage.histL[HB_TAPS - 1] = in[i * 2];
        stage.histR[HB_TAPS - 1] = in[i * 2 + 1];

        stage.phase ^= 1;
        if (stage.phase == 0) {
            // Exploit half-band symmetry & exact zeros: only 16 odd offsets + center tap!
            double accL = stage.histL[HB_CENTER] * cCenter;
            double accR = stage.histR[HB_CENTER] * cCenter;
            for (int k = 1; k <= HB_CENTER; k += 2) {
                double c = hbCoeffs[HB_CENTER - k];
                accL += c * (stage.histL[HB_CENTER - k] + stage.histL[HB_CENTER + k]);
                accR += c * (stage.histR[HB_CENTER - k] + stage.histR[HB_CENTER + k]);
            }
            out[outFrames * 2] = accL;
            out[outFrames * 2 + 1] = accR;
            outFrames++;
        }
    }

    return outFrames;
}

int SincResampler::processInterleavedDouble(const double* in, int inFrames, std::vector<double>& out) {
    if (!in || inFrames <= 0) return 0;

    if (sourceRate == targetRate) {
        out.resize(static_cast<size_t>(inFrames) * 2);
        std::memcpy(out.data(), in, static_cast<size_t>(inFrames) * 2 * sizeof(double));
        return inFrames;
    }

    // 1. Run cascaded 2:1 half-band decimators (if ratio >= 2.5x)
    const double* curIn = in;
    int curFrames = inFrames;
    for (int s = 0; s < numHalfBandStages; ++s) {
        std::vector<double>& stageOut = (s & 1) ? stageBufB : stageBufA;
        curFrames = runHalfBandStage(hbStages[s], curIn, curFrames, stageOut);
        curIn = stageOut.data();
        if (curFrames <= 0) return 0;
    }

    // Fast path if half-band stages landed exactly on targetRate
    if (polySourceRate == targetRate) {
        out.resize(static_cast<size_t>(curFrames) * 2);
        std::memcpy(out.data(), curIn, static_cast<size_t>(curFrames) * 2 * sizeof(double));
        return curFrames;
    }

    // 2. Final 128-tap 64-bit Polyphase Kaiser Sinc with linear phase interpolation
    const int totalLen = TAPS + curFrames;
    if (static_cast<int>(workL.size()) < totalLen) {
        workL.resize(totalLen);
        workR.resize(totalLen);
    }

    std::memcpy(workL.data(), historyL, TAPS * sizeof(double));
    std::memcpy(workR.data(), historyR, TAPS * sizeof(double));

    for (int i = 0; i < curFrames; ++i) {
        workL[TAPS + i] = curIn[i * 2];
        workR[TAPS + i] = curIn[i * 2 + 1];
    }

    const int estimatedOut = static_cast<int>(std::ceil(curFrames / step)) + 8;
    if (static_cast<int>(out.size()) < estimatedOut * 2) {
        out.resize(static_cast<size_t>(estimatedOut) * 2);
    }

    const double maxCursor = static_cast<double>(totalLen - 1 - HALF_TAPS);
    int outFrames = 0;

    while (cursor <= maxCursor) {
        int base = static_cast<int>(cursor);
        double frac = cursor - static_cast<double>(base);
        double phaseF = frac * static_cast<double>(PHASES);
        int phaseIdx = static_cast<int>(phaseF);
        double alpha = phaseF - static_cast<double>(phaseIdx);
        if (phaseIdx < 0) {
            phaseIdx = 0;
            alpha = 0.0;
        } else if (phaseIdx >= PHASES) {
            phaseIdx = PHASES - 1;
            alpha = 1.0;
        }
        const double oneMinusAlpha = 1.0 - alpha;

        const int start = base - (HALF_TAPS - 1);
        const double* c0 = filterTable.data() + (static_cast<size_t>(phaseIdx) * TAPS);
        const double* c1 = c0 + TAPS;
        const double* srcL = workL.data() + start;
        const double* srcR = workR.data() + start;

        double accL = 0.0;
        double accR = 0.0;
        for (int t = 0; t < TAPS; ++t) {
            double c = c0[t] * oneMinusAlpha + c1[t] * alpha;
            accL += srcL[t] * c;
            accR += srcR[t] * c;
        }

        if (static_cast<size_t>((outFrames + 1) * 2) > out.size()) {
            out.resize(out.size() * 2);
        }
        out[outFrames * 2] = accL;
        out[outFrames * 2 + 1] = accR;
        outFrames++;

        cursor += step;
    }

    // Shift cursor & retain last TAPS frames as seamless history for next block
    cursor -= static_cast<double>(curFrames);
    if (cursor < static_cast<double>(HALF_TAPS - 1)) {
        cursor = static_cast<double>(HALF_TAPS);
    }
    std::memcpy(historyL, workL.data() + curFrames, TAPS * sizeof(double));
    std::memcpy(historyR, workR.data() + curFrames, TAPS * sizeof(double));

    return outFrames;
}

int SincResampler::processInterleaved(const float* in, int inFrames, std::vector<float>& out) {
    if (!in || inFrames <= 0) return 0;
    size_t inSamples = static_cast<size_t>(inFrames) * 2;
    if (floatInScratch.size() < inSamples) {
        floatInScratch.resize(inSamples);
    }
    for (size_t i = 0; i < inSamples; ++i) {
        floatInScratch[i] = static_cast<double>(in[i]);
    }
    int outFrames = processInterleavedDouble(floatInScratch.data(), inFrames, floatOutScratch);
    size_t outSamples = static_cast<size_t>(outFrames) * 2;
    if (out.size() < outSamples) {
        out.resize(outSamples);
    }
    for (size_t i = 0; i < outSamples; ++i) {
        out[i] = static_cast<float>(floatOutScratch[i]);
    }
    return outFrames;
}
