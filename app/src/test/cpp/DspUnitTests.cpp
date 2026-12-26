/*
 * Copyright (C) 2026 Nexora Authors (https://github.com/Clash-Projects/Nexora-Native)
 *
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Standalone host C++20 verification suite for the native audio DSP pipeline.
 */

#include "DspProcessor.h"
#include "LockFreeRingBuffer.h"
#include "ParametricEq.h"
#include "PcmConverter.h"
#include "SecretsHelper.h"
#include "SoftLimiter.h"
#include "dsd/DsdDecimator.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <limits>
#include <numeric>
#include <string>
#include <thread>
#include <vector>

namespace {

constexpr double kPi = 3.1415926535897932384626433832795;
int gFailures = 0;

void check(bool cond, const char* expr, int line, const char* detail = "") {
    if (!cond) {
        ++gFailures;
        std::fprintf(stderr, "FAIL [line %d]: %s %s\n", line, expr, detail);
    }
}

#define CHECK(cond) check((cond), #cond, __LINE__)
#define CHECK_MSG(cond, msg) check((cond), #cond, __LINE__, (msg))

double toDb(double linear) {
    return 20.0 * std::log10(std::max(linear, 1.0e-12));
}

struct IqProjection {
    double mag;
    double phaseRad;
};

// Coherent single-tone I/Q demodulator across an integer number of samples.
IqProjection measureTone(
    const float* interleaved,
    std::size_t startFrame,
    std::size_t numFrames,
    std::size_t channels,
    std::size_t ch,
    double freqHz,
    double sampleRate) {
    double sumCos = 0.0;
    double sumSin = 0.0;
    const double omega = 2.0 * kPi * freqHz / sampleRate;
    for (std::size_t n = 0; n < numFrames; ++n) {
        const std::size_t idx = startFrame + n;
        const double x = static_cast<double>(interleaved[idx * channels + ch]);
        const double angle = omega * static_cast<double>(idx);
        sumCos += x * std::cos(angle);
        sumSin += x * std::sin(angle);
    }
    const double re = (2.0 / static_cast<double>(numFrames)) * sumCos;
    const double im = (2.0 / static_cast<double>(numFrames)) * sumSin;
    // Signal x(n) = A*sin(w*n + phi) -> cos coeff = A*sin(phi), sin coeff = A*cos(phi)
    return IqProjection{std::hypot(re, im), std::atan2(re, im)};
}

struct RbjCoeffs {
    double b0{1.0}, b1{0.0}, b2{0.0}, a1{0.0}, a2{0.0};
};

RbjCoeffs referenceRbj(
    std::int32_t type,
    double freqHz,
    double gainDb,
    double qVal,
    double sampleRate) {
    const double f = std::clamp(freqHz, 10.0, sampleRate * 0.49);
    const double w = 2.0 * kPi * f / sampleRate;
    const double cs = std::cos(w);
    const double sn = std::sin(w);
    const double q = std::max(qVal, 0.05);
    const double alpha = sn / (2.0 * q);
    const double A = std::pow(10.0, gainDb / 40.0);
    double b0 = 1.0, b1 = 0.0, b2 = 0.0, a0 = 1.0, a1 = 0.0, a2 = 0.0;
    using PEQ = lastwave::audio::ParametricEq;
    switch (type) {
        case PEQ::kLowShelf: {
            const double k = 2.0 * std::sqrt(A) * alpha;
            b0 = A * ((A + 1.0) - (A - 1.0) * cs + k);
            b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cs);
            b2 = A * ((A + 1.0) - (A - 1.0) * cs - k);
            a0 = (A + 1.0) + (A - 1.0) * cs + k;
            a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cs);
            a2 = (A + 1.0) + (A - 1.0) * cs - k;
            break;
        }
        case PEQ::kHighShelf: {
            const double k = 2.0 * std::sqrt(A) * alpha;
            b0 = A * ((A + 1.0) + (A - 1.0) * cs + k);
            b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cs);
            b2 = A * ((A + 1.0) + (A - 1.0) * cs - k);
            a0 = (A + 1.0) - (A - 1.0) * cs + k;
            a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cs);
            a2 = (A + 1.0) - (A - 1.0) * cs - k;
            break;
        }
        case PEQ::kLowPass: {
            b0 = (1.0 - cs) * 0.5;
            b1 = 1.0 - cs;
            b2 = (1.0 - cs) * 0.5;
            a0 = 1.0 + alpha;
            a1 = -2.0 * cs;
            a2 = 1.0 - alpha;
            break;
        }
        case PEQ::kHighPass: {
            b0 = (1.0 + cs) * 0.5;
            b1 = -(1.0 + cs);
            b2 = (1.0 + cs) * 0.5;
            a0 = 1.0 + alpha;
            a1 = -2.0 * cs;
            a2 = 1.0 - alpha;
            break;
        }
        default: {
            b0 = 1.0 + alpha * A;
            b1 = -2.0 * cs;
            b2 = 1.0 - alpha * A;
            a0 = 1.0 + alpha / A;
            a1 = -2.0 * cs;
            a2 = 1.0 - alpha / A;
            break;
        }
    }
    return RbjCoeffs{b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
}

double rbjMag(const RbjCoeffs& c, double freqHz, double sampleRate) {
    const double w = 2.0 * kPi * std::clamp(freqHz, 1.0, sampleRate * 0.49) / sampleRate;
    const double c1 = std::cos(w), s1 = std::sin(w);
    const double c2 = std::cos(2.0 * w), s2 = std::sin(2.0 * w);
    const double nr = c.b0 + c.b1 * c1 + c.b2 * c2;
    const double ni = -c.b1 * s1 - c.b2 * s2;
    const double dr = 1.0 + c.a1 * c1 + c.a2 * c2;
    const double di = -c.a1 * s1 - c.a2 * s2;
    return std::sqrt((nr * nr + ni * ni) / std::max(dr * dr + di * di, 1.0e-24));
}

void clearGlobalParametricEq() {
    lastwave::audio::ParametricEq::publish(
        false, 0.0F, nullptr, nullptr, nullptr, nullptr, nullptr, 0U);
}

// ============================================================================
// 1. SoftLimiter continuity, monotonicity, ceiling, and NaN/Inf resilience
// ============================================================================
void testSoftLimiterSweepAndEdgeCases() {
    using namespace lastwave::audio;

    struct Profile {
        float threshold;
        float ceiling;
    };
    const std::array<Profile, 2> profiles{{
        {kDspSoftKneeThreshold, kDspOutputCeiling},
        {kSafetySoftKneeThreshold, kSafetyCeiling},
    }};

    for (const auto& p : profiles) {
        constexpr int kSteps = 80000;
        constexpr double kDx = 8.0 / kSteps;
        float prevY = -2.0F;
        double maxSlope = 0.0;
        for (int i = 0; i <= kSteps; ++i) {
            const float x = static_cast<float>(-4.0 + static_cast<double>(i) * kDx);
            const float y = applySoftLimit(x, p.threshold, p.ceiling);
            CHECK(std::isfinite(y));
            CHECK(std::abs(y) < p.ceiling);
            CHECK(p.ceiling < 1.0F);
            if (std::abs(x) <= p.threshold) {
                CHECK(y == x);
            }
            if (i > 0) {
                CHECK(y >= prevY);
                const double slope = static_cast<double>(y - prevY) / kDx;
                maxSlope = std::max(maxSlope, slope);
            }
            const float yNeg = applySoftLimit(-x, p.threshold, p.ceiling);
            CHECK(std::abs(y + yNeg) <= 1.0e-6F);
            prevY = y;
        }
        CHECK(maxSlope <= 1.001);

        // C2 check at threshold knee: slope and curvature continuous across |x| = threshold
        const double t = static_cast<double>(p.threshold);
        const double c = static_cast<double>(p.ceiling);
        constexpr double h = 1.0e-4;
        const double ym = applySoftLimit(t - h, t, c);
        const double y0 = applySoftLimit(t, t, c);
        const double yp = applySoftLimit(t + h, t, c);
        const double d1Left = (y0 - ym) / h;
        const double d1Right = (yp - y0) / h;
        const double d2 = (yp - 2.0 * y0 + ym) / (h * h);
        CHECK(std::abs(d1Left - 1.0) < 1.0e-6);
        CHECK(std::abs(d1Right - 1.0) < 1.0e-3);
        CHECK(std::abs(d2) < 0.1);  // smooth C2 knee (would be ~1e6 at a cliff)

        CHECK(applySoftLimit(0.0F, p.threshold, p.ceiling) == 0.0F);
        CHECK(applySoftLimit(std::numeric_limits<float>::quiet_NaN(), p.threshold, p.ceiling) == 0.0F);
        CHECK(applySoftLimit(std::numeric_limits<float>::infinity(), p.threshold, p.ceiling) == 0.0F);
        CHECK(applySoftLimit(-std::numeric_limits<float>::infinity(), p.threshold, p.ceiling) == 0.0F);
    }

    // Double overload edge checks
    CHECK(applySoftLimit(std::numeric_limits<double>::quiet_NaN(), 0.85, 0.95) == 0.0);
    CHECK(std::abs(applySoftLimit(100.0, 0.85, 0.95)) < 0.95);
    std::printf("[PASS] testSoftLimiterSweepAndEdgeCases\n");
}

// ============================================================================
// 2. DspProcessor LR4 Mono-Bass phase alignment & crossover flatness
// ============================================================================
void testDspProcessorMonoBassLr4PhaseAndFlatness() {
    clearGlobalParametricEq();
    using lastwave::audio::DspProcessor;

    for (double sr : {44100.0, 48000.0, 96000.0, 192000.0}) {
        DspProcessor dspHardpan;
        dspHardpan.setPeakProtectionEnabled(true);
        dspHardpan.setStudioMasterClarity(true);
        dspHardpan.configure(sr);

        DspProcessor dspMono;
        dspMono.setPeakProtectionEnabled(true);
        dspMono.setStudioMasterClarity(true);
        dspMono.configure(sr);

        const std::size_t settleFrames = static_cast<std::size_t>(sr * 0.25);
        const std::size_t measFrames = static_cast<std::size_t>(sr * 0.20);
        const std::size_t totalFrames = settleFrames + measFrames;
        std::vector<float> bufHard(totalFrames * 2U);
        std::vector<float> bufMono(totalFrames * 2U);

        // Verify crossover region 80..250 Hz: sum flatness <= +-0.05 dB & phase error < 1 deg.
        for (double f : {80.0, 100.0, 130.0, 160.0, 200.0, 250.0}) {
            dspHardpan.reset();
            dspMono.reset();
            const double w = 2.0 * kPi * f / sr;
            for (std::size_t n = 0; n < totalFrames; ++n) {
                const float s = static_cast<float>(0.20 * std::sin(w * static_cast<double>(n)));
                bufHard[n * 2U] = s;
                bufHard[n * 2U + 1U] = 0.0F;
                bufMono[n * 2U] = 0.5F * s;
                bufMono[n * 2U + 1U] = 0.5F * s;
            }
            dspHardpan.process(bufHard.data(), static_cast<std::int32_t>(totalFrames), 2);
            dspMono.process(bufMono.data(), static_cast<std::int32_t>(totalFrames), 2);

            // Compare sum (L+R) energy against mono input -> verifies LP_LR4 + HP_LR4 allpass flatness!
            std::vector<float> sumHard(measFrames);
            std::vector<float> sumMono(measFrames);
            for (std::size_t n = 0; n < measFrames; ++n) {
                const std::size_t idx = (settleFrames + n) * 2U;
                sumHard[n] = bufHard[idx] + bufHard[idx + 1U];
                sumMono[n] = bufMono[idx] + bufMono[idx + 1U];
            }
            const auto iqSumHard = measureTone(sumHard.data(), 0U, measFrames, 1U, 0U, f, sr);
            const auto iqSumMono = measureTone(sumMono.data(), 0U, measFrames, 1U, 0U, f, sr);
            const double sumDeltaDb = toDb(iqSumHard.mag) - toDb(iqSumMono.mag);
            CHECK(std::abs(sumDeltaDb) < 0.05);

            // Check L/R quadrature phase alignment: sin(phaseL - phaseR) ~ 0 (aligned 0 deg or 180 deg)
            const auto iqL = measureTone(bufHard.data(), settleFrames, measFrames, 2U, 0U, f, sr);
            const auto iqR = measureTone(bufHard.data(), settleFrames, measFrames, 2U, 1U, f, sr);
            if (iqR.mag > 1.0e-4) {
                const double sinPhaseErr = std::abs(std::sin(iqL.phaseRad - iqR.phaseRad));
                CHECK(sinPhaseErr < std::sin(1.0 * kPi / 180.0));
            }
        }

        // Verify deep bass (35 Hz) is cleanly folded to mono
        dspHardpan.reset();
        const double w35 = 2.0 * kPi * 35.0 / sr;
        for (std::size_t n = 0; n < totalFrames; ++n) {
            bufHard[n * 2U] = static_cast<float>(0.25 * std::sin(w35 * static_cast<double>(n)));
            bufHard[n * 2U + 1U] = 0.0F;
        }
        dspHardpan.process(bufHard.data(), static_cast<std::int32_t>(totalFrames), 2);
        double sideSq = 0.0, midSq = 0.0;
        for (std::size_t n = settleFrames; n < totalFrames; ++n) {
            const double l = bufHard[n * 2U];
            const double r = bufHard[n * 2U + 1U];
            const double m = 0.5 * (l + r);
            const double s = 0.5 * (l - r);
            midSq += m * m;
            sideSq += s * s;
        }
        CHECK(std::sqrt(sideSq / std::max(midSq, 1.0e-18)) < 0.02);
    }
    std::printf("[PASS] testDspProcessorMonoBassLr4PhaseAndFlatness\n");
}

// ============================================================================
// 3. Air Exciter monotonicity & boundedness
// ============================================================================
void testAirExciterMonotonicity() {
    using namespace lastwave::audio;
    constexpr int kSteps = 100000;
    constexpr double kDx = 10.0 / kSteps;
    float prev = applyAirExciter(-5.0F);
    CHECK(std::isfinite(prev) && std::abs(prev) < 1.0F);
    for (int i = 1; i <= kSteps; ++i) {
        const float x = static_cast<float>(-5.0 + static_cast<double>(i) * kDx);
        const float y = applyAirExciter(x);
        CHECK(std::isfinite(y));
        CHECK(std::abs(y) < 1.0F);
        CHECK(y >= prev);
        if (std::abs(x) <= 3.8F) {
            CHECK(y > prev);
        }
        prev = y;
    }
    float prevCoarse = applyAirExciter(-5.0F);
    for (int i = 1; i <= 10000; ++i) {
        const float x = static_cast<float>(-5.0 + static_cast<double>(i) * 1.0e-3);
        const float y = applyAirExciter(x);
        CHECK(y > prevCoarse);
        prevCoarse = y;
    }
    CHECK(applyAirExciter(std::numeric_limits<float>::quiet_NaN()) == 0.0F);
    CHECK(applyAirExciter(std::numeric_limits<float>::infinity()) == 0.0F);
    CHECK(applyAirExciter(-std::numeric_limits<float>::infinity()) == 0.0F);
    std::printf("[PASS] testAirExciterMonotonicity\n");
}

// ============================================================================
// 4. Clarity configure() vs applyClarityTrim() parity
// ============================================================================
void testClarityConfigureVsApplyTrimParity() {
    clearGlobalParametricEq();
    using lastwave::audio::DspProcessor;

    constexpr double sr = 48000.0;
    DspProcessor ref;
    ref.setPeakProtectionEnabled(false);
    ref.setStudioMasterClarity(true);
    ref.configure(sr);

    DspProcessor trimmed;
    trimmed.setPeakProtectionEnabled(false);
    trimmed.setStudioMasterClarity(true);
    trimmed.configure(sr);
    const std::array<float, DspProcessor::kClarityTrimCount> tinyTrims{
        0.001F, 0.001F, 0.001F, 0.001F, 0.001F, 0.001F, 0.001F, 0.001F};
    trimmed.setClarityTrims(tinyTrims.data(), tinyTrims.size());

    // Settle trims first (~50 ms)
    std::vector<float> warmup(4800 * 2U, 0.0F);
    trimmed.process(warmup.data(), 4800, 2);

    constexpr std::size_t kSettle = 4800;
    constexpr std::size_t kMeas = 4800;
    std::vector<float> bufRef((kSettle + kMeas) * 2U);
    std::vector<float> bufTrim((kSettle + kMeas) * 2U);

    double maxDeltaDb = 0.0;
    for (int i = 0; i < 24; ++i) {
        const double f = 20.0 * std::pow(20000.0 / 20.0, static_cast<double>(i) / 23.0);
        ref.reset();
        trimmed.reset();
        const double w = 2.0 * kPi * f / sr;
        for (std::size_t n = 0; n < kSettle + kMeas; ++n) {
            const float s = static_cast<float>(0.10 * std::sin(w * static_cast<double>(n)));
            bufRef[n * 2U] = s;
            bufRef[n * 2U + 1U] = s;
            bufTrim[n * 2U] = s;
            bufTrim[n * 2U + 1U] = s;
        }
        ref.process(bufRef.data(), static_cast<std::int32_t>(kSettle + kMeas), 2);
        trimmed.process(bufTrim.data(), static_cast<std::int32_t>(kSettle + kMeas), 2);
        const auto mRef = measureTone(bufRef.data(), kSettle, kMeas, 2U, 0U, f, sr);
        const auto mTrim = measureTone(bufTrim.data(), kSettle, kMeas, 2U, 0U, f, sr);
        const double deltaDb = std::abs(toDb(mTrim.mag) - toDb(mRef.mag));
        maxDeltaDb = std::max(maxDeltaDb, deltaDb);
    }
    CHECK(maxDeltaDb < 0.05);

    // Also verify all presets apply smoothly without NaN/clip
    for (int preset : {DspProcessor::kClarityPresetSpeaker,
                       DspProcessor::kClarityPresetHeadphone,
                       DspProcessor::kClarityPresetDac}) {
        trimmed.setClarityPreset(preset);
        std::vector<float> testBuf(4096 * 2U, 0.0F);
        for (std::size_t n = 0; n < 4096; ++n) {
            testBuf[n * 2U] = 0.25F * std::sin(2.0F * 3.14159F * 1000.0F * static_cast<float>(n) / 48000.0F);
            testBuf[n * 2U + 1U] = -testBuf[n * 2U];
        }
        trimmed.process(testBuf.data(), 4096, 2);
        for (float v : testBuf) {
            CHECK(std::isfinite(v) && std::abs(v) <= 1.0F);
        }
    }
    std::printf("[PASS] testClarityConfigureVsApplyTrimParity (maxDelta=%.5f dB)\n", maxDeltaDb);
}

// ============================================================================
// 5. Clarity deactivate zero-leak filter state clearing
// ============================================================================
void testClarityDeactivateZeroLeakClearing() {
    clearGlobalParametricEq();
    using lastwave::audio::DspProcessor;

    DspProcessor dsp;
    dsp.setPeakProtectionEnabled(true);
    dsp.setStudioMasterClarity(true);
    dsp.configure(48000.0);

    // Feed loud Hann-windowed multi-tone asymmetric stereo signal to excite all stages
    // without introducing an artificial step DC offset at buffer end.
    constexpr std::size_t kExcite = 2400;
    std::vector<float> excite(kExcite * 2U, 0.0F);
    for (std::size_t n = 0; n < kExcite; ++n) {
        const double w = 0.5 * (1.0 - std::cos(2.0 * kPi * static_cast<double>(n) / static_cast<double>(kExcite - 1U)));
        const double t = static_cast<double>(n) / 48000.0;
        const double sig = w * 0.20 * (std::sin(2.0 * kPi * 40.0 * t) +
                                       std::sin(2.0 * kPi * 130.0 * t) +
                                       std::sin(2.0 * kPi * 1000.0 * t) +
                                       std::sin(2.0 * kPi * 8000.0 * t));
        excite[n * 2U] = static_cast<float>(sig);
        excite[n * 2U + 1U] = static_cast<float>(-0.5 * sig);
    }
    dsp.process(excite.data(), static_cast<std::int32_t>(kExcite), 2);

    // Deactivate Clarity and run zeros past the 50 ms fade-out + 10 Hz DC blocker settle
    dsp.setStudioMasterClarity(false);
    std::vector<float> fadeZeros(16384 * 2U, 0.0F);
    dsp.process(fadeZeros.data(), 16384, 2);

    // Re-enable Clarity and feed exact zeros; cleared filters must leak < 1e-6.
    dsp.setStudioMasterClarity(true);
    std::vector<float> probeZeros(512 * 2U, 0.0F);
    dsp.process(probeZeros.data(), 512, 2);

    float maxLeak = 0.0F;
    for (float s : probeZeros) {
        CHECK(std::isfinite(s));
        maxLeak = std::max(maxLeak, std::abs(s));
    }
    CHECK(maxLeak < 1.0e-6F);
    std::printf("[PASS] testClarityDeactivateZeroLeakClearing (maxLeak=%.2e)\n", maxLeak);
}

// ============================================================================
// 6. ParametricEq constant-Q RBJ accuracy at 44.1 / 48 / 96 / 192 kHz
// ============================================================================
void testParametricEqConstantQRbjAccuracy() {
    using PEQ = lastwave::audio::ParametricEq;

    // AutoEQ HD600-inspired 10-filter profile + HPF/LPF Q=0.7071 + tiny <0.5 dB filter
    const std::array<std::int32_t, 12> types{
        PEQ::kHighPass, PEQ::kLowShelf, PEQ::kPeaking, PEQ::kPeaking,
        PEQ::kPeaking, PEQ::kPeaking, PEQ::kPeaking, PEQ::kPeaking,
        PEQ::kPeaking, PEQ::kPeaking, PEQ::kHighShelf, PEQ::kLowPass,
    };
    const std::array<float, 12> freqs{
        20.0F, 105.0F, 160.0F, 480.0F, 1150.0F, 2100.0F,
        3450.0F, 4850.0F, 6200.0F, 8500.0F, 10000.0F, 18000.0F,
    };
    const std::array<float, 12> gains{
        0.0F, 5.2F, -1.8F, 0.4F, -0.35F, 1.2F,
        -3.6F, 2.4F, 1.1F, -2.1F, 1.8F, 0.0F,
    };
    const std::array<float, 12> qs{
        0.70710678F, 0.70F, 1.40F, 3.00F, 2.50F, 4.00F,
        2.80F, 3.50F, 5.00F, 2.20F, 0.70F, 0.70710678F,
    };
    const std::array<std::uint8_t, 12> enabled{1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1};
    constexpr float kPreampDb = -6.0F;

    PEQ::publish(
        true, kPreampDb, types.data(), freqs.data(), gains.data(), qs.data(), enabled.data(), 12U);

    double worstErrDb = 0.0;
    for (double sr : {44100.0, 48000.0, 96000.0, 192000.0}) {
        PEQ eq;
        eq.configure(sr, 2);
        const std::size_t settle = static_cast<std::size_t>(sr * 0.25);
        const std::size_t meas = static_cast<std::size_t>(sr * 0.15);
        std::vector<float> buf((settle + meas) * 2U);

        for (double probeHz : {30.0, 105.0, 220.0, 480.0, 1150.0, 2100.0,
                               3450.0, 4850.0, 6200.0, 8500.0, 12000.0, 16000.0}) {
            eq.reset();
            const double w = 2.0 * kPi * probeHz / sr;
            constexpr double kAmp = 0.05;  // stay strictly below limiter threshold
            for (std::size_t n = 0; n < settle + meas; ++n) {
                const float s = static_cast<float>(kAmp * std::sin(w * static_cast<double>(n)));
                buf[n * 2U] = s;
                buf[n * 2U + 1U] = s;
            }
            CHECK(eq.process(buf.data(), static_cast<std::int32_t>(settle + meas), 2));
            const auto outL = measureTone(buf.data(), settle, meas, 2U, 0U, probeHz, sr);
            const auto outR = measureTone(buf.data(), settle, meas, 2U, 1U, probeHz, sr);
            const double measuredDb = toDb(outL.mag / kAmp);
            const double measuredRDb = toDb(outR.mag / kAmp);

            double analyticalGain = std::pow(10.0, static_cast<double>(kPreampDb) / 20.0);
            for (std::size_t i = 0; i < 12U; ++i) {
                if (freqs[i] < sr * 0.49) {
                    analyticalGain *= rbjMag(
                        referenceRbj(types[i], freqs[i], gains[i], qs[i], sr), probeHz, sr);
                }
            }
            const double analyticalDb = toDb(analyticalGain);
            const double reportedDb = PEQ::responseDb(sr, probeHz);
            const double err = std::abs(measuredDb - analyticalDb);
            worstErrDb = std::max(worstErrDb, err);
            CHECK(err < 0.05);
            CHECK(std::abs(measuredDb - measuredRDb) < 1.0e-4);
            CHECK(std::abs(reportedDb - analyticalDb) < 1.0e-6);
        }
    }
    clearGlobalParametricEq();
    std::printf("[PASS] testParametricEqConstantQRbjAccuracy (worstErr=%.5f dB)\n", worstErrDb);
}

// ============================================================================
// 7. ParametricEq SR/ch-invariant preamp smoothing, slot-change fade, TSan stress
// ============================================================================
void testParametricEqSmoothingFadeAndConcurrency() {
    using PEQ = lastwave::audio::ParametricEq;

    // 7a. Measure 10%->90% preamp step time across mono/stereo & 44.1/48/96/192 kHz.
    // Also verifies stepping continues when enabled==false and activeCount==0.
    constexpr double kExpectedMs = 15.0 * 2.1972245773362196;  // 15 ms * ln(9) = 32.958 ms
    for (double sr : {44100.0, 48000.0, 96000.0, 192000.0}) {
        for (std::int32_t ch : {1, 2}) {
            PEQ::publish(true, -12.0F, nullptr, nullptr, nullptr, nullptr, nullptr, 0U);
            PEQ eq;
            eq.configure(sr, ch);  // snaps smoothPreampGain_ to 10^(-12/20)

            // Disable PEQ completely (enabled==false, activeCount==0): preamp must still ramp to 1.0!
            PEQ::publish(false, 0.0F, nullptr, nullptr, nullptr, nullptr, nullptr, 0U);
            const std::size_t frames = static_cast<std::size_t>(sr * 0.25);
            std::vector<float> buf(frames * static_cast<std::size_t>(ch), 1.0F);
            CHECK(eq.process(buf.data(), static_cast<std::int32_t>(frames), ch));

            const double gStart = std::pow(10.0, -12.0 / 20.0);
            const double g10 = gStart + 0.10 * (1.0 - gStart);
            const double g90 = gStart + 0.90 * (1.0 - gStart);
            std::size_t idx10 = frames, idx90 = frames;
            for (std::size_t n = 0; n < frames; ++n) {
                const double val = static_cast<double>(buf[n * static_cast<std::size_t>(ch)]);
                if (idx10 == frames && val >= g10) idx10 = n;
                if (idx90 == frames && val >= g90) idx90 = n;
                if (ch == 2) {
                    CHECK(std::abs(buf[n * 2U] - buf[n * 2U + 1U]) < 1.0e-6F);
                }
            }
            CHECK(idx10 < idx90 && idx90 < frames);
            const double riseMs = static_cast<double>(idx90 - idx10) * 1000.0 / sr;
            CHECK(std::abs(riseMs - kExpectedMs) / kExpectedMs < 0.05);
        }
    }

    // 7b. Slot-change fade from unity & per-frame fade decrement + SR snap
    {
        const std::array<std::int32_t, 2> types{PEQ::kPeaking, PEQ::kPeaking};
        const std::array<float, 2> freqs{120.0F, 2000.0F};
        const std::array<float, 2> gains{6.0F, -6.0F};
        const std::array<float, 2> qs{1.0F, 1.0F};
        std::array<std::uint8_t, 2> en{1, 1};

        PEQ::publish(true, 0.0F, types.data(), freqs.data(), gains.data(), qs.data(), en.data(), 2U);
        PEQ eq;
        eq.configure(48000.0, 2);
        std::vector<float> buf(2048 * 2U, 0.1F);
        CHECK(eq.process(buf.data(), 2048, 2));

        // Disable filter 0 so it fades smoothly to unity while filter 1 stays in-slot
        // with zero state reset or click discontinuity at 2000 Hz.
        {
            std::vector<float> warm2k(4800 * 2U);
            for (std::size_t n = 0; n < 4800; ++n) {
                const float s = 0.2F * std::sin(2.0F * 3.14159265F * 2000.0F * static_cast<float>(n) / 48000.0F);
                warm2k[n * 2U] = s;
                warm2k[n * 2U + 1U] = s;
            }
            CHECK(eq.process(warm2k.data(), 4800, 2));
            const float prevOut = warm2k[(4800 - 1U) * 2U];

            en[0] = 0;
            PEQ::publish(true, 0.0F, types.data(), freqs.data(), gains.data(), qs.data(), en.data(), 2U);
            std::vector<float> next2k(2048 * 2U);
            for (std::size_t n = 0; n < 2048; ++n) {
                const float s = 0.2F * std::sin(2.0F * 3.14159265F * 2000.0F * static_cast<float>(4800 + n) / 48000.0F);
                next2k[n * 2U] = s;
                next2k[n * 2U + 1U] = s;
            }
            CHECK(eq.process(next2k.data(), 2048, 2));
            const float firstOut = next2k[0];
            // Continuous 2000 Hz wave at 48 kHz advances max ~0.2 * 0.5 * 2pi * 2000/48000 ~ 0.026 per sample
            CHECK(std::abs(firstOut - prevOut) < 0.04F);
            for (std::size_t n = 0; n < 2048; ++n) {
                CHECK(std::isfinite(next2k[n * 2U]) && std::isfinite(next2k[n * 2U + 1U]));
                CHECK(std::abs(next2k[n * 2U] - next2k[n * 2U + 1U]) < 1.0e-6F);
            }
        }

        // Reconfigure at 96 kHz: coefficients must snap (no 48k->96k coefficient fade)
        eq.configure(96000.0, 2);
        const std::size_t settle = 9600;
        const std::size_t meas = 9600;
        std::vector<float> hiBuf((settle + meas) * 2U);
        for (std::size_t n = 0; n < settle + meas; ++n) {
            const float s = 0.05F * std::sin(2.0F * 3.14159265F * 2000.0F * static_cast<float>(n) / 96000.0F);
            hiBuf[n * 2U] = s;
            hiBuf[n * 2U + 1U] = s;
        }
        CHECK(eq.process(hiBuf.data(), static_cast<std::int32_t>(settle + meas), 2));
        const auto m = measureTone(hiBuf.data(), settle, meas, 2U, 0U, 2000.0, 96000.0);
        CHECK(std::abs(toDb(m.mag / 0.05) - (-6.0)) < 0.05);
    }

    // 7c. 100k-iteration concurrent writer + audio + probe TSan stress test
    {
        std::atomic<bool> writerDone{false};
        std::thread writer([&]() {
            std::array<std::int32_t, 8> t{0, 1, 2, 3, 4, 0, 0, 0};
            std::array<float, 8> f{100.0F, 300.0F, 1000.0F, 3000.0F, 8000.0F, 500.0F, 2000.0F, 6000.0F};
            std::array<float, 8> g{};
            std::array<float, 8> q{0.7F, 0.8F, 1.0F, 0.707F, 0.707F, 2.0F, 1.5F, 1.2F};
            std::array<std::uint8_t, 8> on{1, 1, 1, 1, 1, 1, 1, 1};
            for (int iter = 0; iter < 100000; ++iter) {
                const bool en = (iter % 17) != 0;
                const float pre = static_cast<float>((iter % 11) - 5) * 0.5F;
                const std::size_t cnt = static_cast<std::size_t>(iter % 9);
                for (std::size_t k = 0; k < 8U; ++k) {
                    g[k] = static_cast<float>(((iter + static_cast<int>(k)) % 13) - 6) * 0.5F;
                    on[k] = static_cast<std::uint8_t>(((iter + static_cast<int>(k)) % 3) != 0);
                }
                PEQ::publish(en, pre, t.data(), f.data(), g.data(), q.data(), on.data(), cnt);
            }
            writerDone.store(true, std::memory_order_release);
        });

        std::thread audioFloat([&]() {
            PEQ eq;
            eq.configure(48000.0, 2);
            std::vector<float> buf(128 * 2U);
            while (!writerDone.load(std::memory_order_acquire)) {
                for (std::size_t i = 0; i < buf.size(); ++i) {
                    buf[i] = 0.25F * std::sin(0.1F * static_cast<float>(i));
                }
                (void) eq.process(buf.data(), 128, 2);
                for (float v : buf) {
                    CHECK(std::isfinite(v) && std::abs(v) <= 1.0F);
                }
            }
        });

        std::thread audioPcm([&]() {
            PEQ eq;
            eq.configure(96000.0, 2);
            std::vector<std::uint8_t> pcm(128U * 2U * 4U);
            while (!writerDone.load(std::memory_order_acquire)) {
                for (std::size_t f = 0; f < 128U * 2U; ++f) {
                    const std::int32_t sample = static_cast<std::int32_t>(
                        300000000.0 * std::sin(0.05 * static_cast<double>(f)));
                    std::memcpy(pcm.data() + f * 4U, &sample, sizeof(sample));
                }
                (void) eq.processPcm(pcm.data(), pcm.size(), PEQ::kPcm32);
                (void) PEQ::isEngaged();
                const double resp = PEQ::responseDb(96000.0, 1000.0);
                CHECK(std::isfinite(resp));
            }
        });

        writer.join();
        audioFloat.join();
        audioPcm.join();
    }
    clearGlobalParametricEq();
    std::printf("[PASS] testParametricEqSmoothingFadeAndConcurrency\n");
}

// ============================================================================
// 8. ParametricEq kPcm32 SNR > 140 dB, kPcm16/24 TPDF dither, stereo limiter
// ============================================================================
void testParametricEqPcmPrecisionDitherAndLimiter() {
    using PEQ = lastwave::audio::ParametricEq;

    // 8a. kPcm32 double precision SNR > 140 dB (float32 narrowing would cap distortion)
    {
        const std::int32_t type = PEQ::kPeaking;
        const float freq = 25.0F;   // minimal effect at 1 kHz, keeps PEQ active
        const float gain = -0.2F;
        const float q = 2.0F;
        const std::uint8_t on = 1U;
        PEQ::publish(true, 0.0F, &type, &freq, &gain, &q, &on, 1U);

        PEQ eq;
        eq.configure(48000.0, 2);
        constexpr std::size_t kSettle = 48000;
        constexpr std::size_t kMeas = 4096;
        constexpr std::size_t kTotal = kSettle + kMeas;
        std::vector<std::uint8_t> pcm(kTotal * 2U * 4U);
        constexpr double kToneHz = 1000.0;
        constexpr double kScale = 0.8 * 2147483648.0;
        for (std::size_t n = 0; n < kTotal; ++n) {
            const auto sample = static_cast<std::int32_t>(
                std::llround(kScale * std::sin(2.0 * kPi * kToneHz * static_cast<double>(n) / 48000.0)));
            std::memcpy(pcm.data() + (n * 2U) * 4U, &sample, 4U);
            std::memcpy(pcm.data() + (n * 2U + 1U) * 4U, &sample, 4U);
        }
        CHECK(eq.processPcm(pcm.data(), pcm.size(), PEQ::kPcm32));

        // Fit ideal A*cos(wt) + B*sin(wt) to measured left channel and compute residual noise/distortion
        std::vector<double> norm(kMeas);
        for (std::size_t n = 0; n < kMeas; ++n) {
            std::int32_t v = 0;
            std::memcpy(&v, pcm.data() + ((kSettle + n) * 2U) * 4U, 4U);
            norm[n] = static_cast<double>(v) / 2147483648.0;
        }
        double sumC = 0.0, sumS = 0.0;
        for (std::size_t n = 0; n < kMeas; ++n) {
            const double ang = 2.0 * kPi * kToneHz * static_cast<double>(kSettle + n) / 48000.0;
            sumC += norm[n] * std::cos(ang);
            sumS += norm[n] * std::sin(ang);
        }
        const double coefC = (2.0 / static_cast<double>(kMeas)) * sumC;
        const double coefS = (2.0 / static_cast<double>(kMeas)) * sumS;
        // Wait: 1000 Hz at 48000 Hz over 4096 samples is non-integer cycles (85.333),
        // so solve exact 2x2 least squares for {cos, sin} + DC!
        double mCC = 0.0, mCS = 0.0, mSS = 0.0, rhsC = 0.0, rhsS = 0.0;
        for (std::size_t n = 0; n < kMeas; ++n) {
            const double ang = 2.0 * kPi * kToneHz * static_cast<double>(kSettle + n) / 48000.0;
            const double c = std::cos(ang);
            const double s = std::sin(ang);
            mCC += c * c;
            mCS += c * s;
            mSS += s * s;
            rhsC += norm[n] * c;
            rhsS += norm[n] * s;
        }
        const double det = mCC * mSS - mCS * mCS;
        const double fitC = (rhsC * mSS - rhsS * mCS) / det;
        const double fitS = (mCC * rhsS - mCS * rhsC) / det;
        (void) coefC;
        (void) coefS;
        double sigPow = 0.0, errPow = 0.0;
        for (std::size_t n = 0; n < kMeas; ++n) {
            const double ang = 2.0 * kPi * kToneHz * static_cast<double>(kSettle + n) / 48000.0;
            const double pred = fitC * std::cos(ang) + fitS * std::sin(ang);
            const double err = norm[n] - pred;
            sigPow += pred * pred;
            errPow += err * err;
        }
        const double snrDb = 10.0 * std::log10(sigPow / std::max(errPow, 1.0e-30));
        CHECK(snrDb > 140.0);
        std::printf("[INFO] kPcm32 coherent SNR = %.2f dB\n", snrDb);
    }

    // 8b. kPcm16 TPDF dither suppresses quantization harmonics on low-level (-65 dBFS) sine
    {
        const std::int32_t type = PEQ::kPeaking;
        const float freq = 20.0F;
        const float gain = -0.05F;
        const float q = 1.0F;
        const std::uint8_t on = 1U;
        PEQ::publish(true, 0.0F, &type, &freq, &gain, &q, &on, 1U);

        PEQ eq;
        eq.configure(48000.0, 2);
        constexpr std::size_t kN = 4096;  // exact coherent bin: k = 128 -> f = 1500 Hz at 48 kHz
        constexpr double kToneHz = 48000.0 * 128.0 / static_cast<double>(kN);
        std::vector<std::uint8_t> pcm(kN * 2U * 2U);
        const double amp16 = std::pow(10.0, -65.0 / 20.0) * 32768.0;  // ~18.4 LSB peak
        for (std::size_t n = 0; n < kN; ++n) {
            const double v = amp16 * std::sin(2.0 * kPi * kToneHz * static_cast<double>(n) / 48000.0);
            const auto s = static_cast<std::int16_t>(std::llround(v));
            std::memcpy(pcm.data() + (n * 2U) * 2U, &s, 2U);
            std::memcpy(pcm.data() + (n * 2U + 1U) * 2U, &s, 2U);
        }
        CHECK(eq.processPcm(pcm.data(), pcm.size(), PEQ::kPcm16));

        std::vector<double> out(kN);
        for (std::size_t n = 0; n < kN; ++n) {
            std::int16_t s = 0;
            std::memcpy(&s, pcm.data() + (n * 2U) * 2U, 2U);
            out[n] = static_cast<double>(s) / 32768.0;
        }
        auto binMag = [&](std::size_t bin) {
            double re = 0.0, im = 0.0;
            for (std::size_t n = 0; n < kN; ++n) {
                const double ang = 2.0 * kPi * static_cast<double>(bin * n) / static_cast<double>(kN);
                re += out[n] * std::cos(ang);
                im -= out[n] * std::sin(ang);
            }
            return std::hypot(re, im) * (2.0 / static_cast<double>(kN));
        };
        const double f1 = binMag(128U);
        const double h3 = binMag(3U * 128U);
        const double h5 = binMag(5U * 128U);
        const double h7 = binMag(7U * 128U);
        CHECK(toDb(f1) > -66.0 && toDb(f1) < -64.0);
        // With TPDF dither at -65 dBFS, 3rd/5th/7th harmonics sit near the dither noise floor (< -95 dBFS)
        CHECK(toDb(h3) < -92.0);
        CHECK(toDb(h5) < -92.0);
        CHECK(toDb(h7) < -92.0);
    }

    // 8c. kPcm24Packed & kPcmFloat + stereo-linked limiter guarding preamp, <=0.5 dB boost, HPF
    {
        // Positive preamp only (0 filters): stereo-linked limiter must engage & keep L/R ratio!
        PEQ::publish(true, 6.0F, nullptr, nullptr, nullptr, nullptr, nullptr, 0U);
        PEQ eq;
        eq.configure(48000.0, 2);
        std::vector<float> buf(1024 * 2U);
        for (std::size_t n = 0; n < 1024; ++n) {
            buf[n * 2U] = 0.85F;
            buf[n * 2U + 1U] = 0.425F;
        }
        CHECK(eq.process(buf.data(), 1024, 2));
        for (std::size_t n = 0; n < 1024; ++n) {
            const float l = buf[n * 2U];
            const float r = buf[n * 2U + 1U];
            CHECK(std::isfinite(l) && std::isfinite(r));
            CHECK(std::abs(l) < 1.0F && std::abs(r) < 1.0F);
        }
        // Check steady-state L/R ratio preserved (stereo-linked, not unlinked!)
        const double ratio = static_cast<double>(buf[1000 * 2U]) /
            static_cast<double>(buf[1000 * 2U + 1U]);
        CHECK(std::abs(ratio - 2.0) < 0.05);

        // Gain <= 0.5 dB + resonant HPF (Q=3.0) + kPcmFloat NaN/clamp guard
        const std::array<std::int32_t, 2> types{PEQ::kHighPass, PEQ::kPeaking};
        const std::array<float, 2> freqs{80.0F, 1000.0F};
        const std::array<float, 2> gains{0.0F, 0.3F};
        const std::array<float, 2> qs{3.0F, 2.0F};
        const std::array<std::uint8_t, 2> on{1U, 1U};
        PEQ::publish(true, 0.0F, types.data(), freqs.data(), gains.data(), qs.data(), on.data(), 2U);
        eq.configure(48000.0, 2);

        std::vector<std::uint8_t> floatBytes(256 * 2U * 4U);
        for (std::size_t n = 0; n < 256; ++n) {
            float l = (n == 0) ? std::numeric_limits<float>::quiet_NaN()
                               : 0.95F * std::sin(2.0F * 3.14159F * 80.0F * static_cast<float>(n) / 48000.0F);
            float r = 0.50F * l;
            if (!std::isfinite(l)) r = 0.0F;
            std::memcpy(floatBytes.data() + (n * 2U) * 4U, &l, 4U);
            std::memcpy(floatBytes.data() + (n * 2U + 1U) * 4U, &r, 4U);
        }
        CHECK(eq.processPcm(floatBytes.data(), floatBytes.size(), PEQ::kPcmFloat));
        for (std::size_t i = 0; i < 256 * 2U; ++i) {
            float v = 0.0F;
            std::memcpy(&v, floatBytes.data() + i * 4U, 4U);
            CHECK(std::isfinite(v) && std::abs(v) <= 1.0F);
        }

        // kPcm24Packed roundtrip
        std::vector<std::uint8_t> pcm24(512 * 2U * 3U, 0U);
        for (std::size_t n = 0; n < 512; ++n) {
            const std::int32_t s = static_cast<std::int32_t>(
                1000000.0 * std::sin(2.0 * kPi * 1000.0 * static_cast<double>(n) / 48000.0));
            const auto u = static_cast<std::uint32_t>(s);
            for (std::size_t ch = 0; ch < 2U; ++ch) {
                std::uint8_t* p = pcm24.data() + (n * 2U + ch) * 3U;
                p[0] = static_cast<std::uint8_t>(u & 0xFFU);
                p[1] = static_cast<std::uint8_t>((u >> 8U) & 0xFFU);
                p[2] = static_cast<std::uint8_t>((u >> 16U) & 0xFFU);
            }
        }
        CHECK(eq.processPcm(pcm24.data(), pcm24.size(), PEQ::kPcm24Packed));
    }

    clearGlobalParametricEq();
    std::printf("[PASS] testParametricEqPcmPrecisionDitherAndLimiter\n");
}

// ============================================================================
// 9. DsdDecimator frequency response & Nyquist stopband across {8,16,32,64,128}
// ============================================================================
std::vector<std::uint8_t> encodeDsd2ndOrderDsm(
    double toneHz,
    double amp,
    double dsdRateHz,
    std::size_t numBytes,
    bool lsbFirst) {
    // 2nd-order CIFB delta-sigma modulator generating 1-bit PDM stream.
    std::vector<std::uint8_t> bytes(numBytes, 0U);
    double int1 = 0.0;
    double int2 = 0.0;
    double yPrev = 1.0;
    const double w = 2.0 * kPi * toneHz / dsdRateHz;
    std::size_t bitIdx = 0;
    for (std::size_t byteIdx = 0; byteIdx < numBytes; ++byteIdx) {
        std::uint8_t b = 0U;
        for (int bit = 0; bit < 8; ++bit) {
            const double x = amp * std::sin(w * static_cast<double>(bitIdx++));
            int1 += 0.5 * (x - yPrev);
            int2 += 0.5 * (int1 - yPrev);
            const double y = (int2 >= 0.0) ? 1.0 : -1.0;
            yPrev = y;
            if (y > 0.0) {
                const int shift = lsbFirst ? bit : (7 - bit);
                b |= static_cast<std::uint8_t>(1U << shift);
            }
        }
        bytes[byteIdx] = b;
    }
    return bytes;
}

void testDsdDecimatorResponseAndStopband() {
    using lastwave::dsd::DsdDecimator;
    constexpr double kOutRate = 176400.0;

    for (std::int32_t dec : {8, 16, 32, 64, 128}) {
        const double dsdRate = kOutRate * static_cast<double>(dec);
        const std::size_t stepBytes = static_cast<std::size_t>(dec / 8);
        // At OSR=8 (dec=8) a 2nd-order DSM has higher shaped noise around 81 kHz;
        // use a longer DFT window (16384 frames) so the FIR stopband stands out clearly.
        const std::size_t outFramesTarget = (dec == 8) ? 16384U : 1600U;
        const std::size_t warmupOut = 256U;
        const std::size_t totalOut = outFramesTarget + warmupOut;
        const std::size_t inByteFrames = totalOut * stepBytes;

        auto measureDsdDb = [&](double toneHz, double aliasMeasureHz) -> double {
            DsdDecimator decimator(1, dec, true);
            const auto dsd = encodeDsd2ndOrderDsm(toneHz, 0.25, dsdRate, inByteFrames, true);
            std::vector<float> out(decimator.maxOutputFrames(inByteFrames), 0.0F);
            const std::size_t produced = decimator.processInterleaved(dsd.data(), inByteFrames, out.data());
            CHECK(produced == totalOut);
            const auto iq = measureTone(
                out.data(), warmupOut, outFramesTarget, 1U, 0U, aliasMeasureHz, kOutRate);
            return toDb(iq.mag);
        };

        const double g1k = measureDsdDb(1000.0, 1000.0);
        const double g20k = measureDsdDb(20000.0, 20000.0);
        const double g40k = measureDsdDb(40000.0, 40000.0);
        // Stopband tone at 95 kHz aliases cleanly to |176400 - 95000| = 81.4 kHz in output!
        const double gStop95k = measureDsdDb(95000.0, kOutRate - 95000.0);

        CHECK(std::abs(g20k - g1k) < 0.1);
        CHECK(std::abs(g40k - g1k) < 0.5);
        CHECK(g1k - gStop95k >= 85.0);
        std::printf(
            "[INFO] DSD dec=%d: 20k=%.4f dB, 40k=%.4f dB, 95k stopband=%.2f dB\n",
            dec, g20k - g1k, g40k - g1k, gStop95k - g1k);
    }

    // Soft ceiling on full-scale +1 DC (0xFF), idle (0x55), planar vs interleaved, MSB vs LSB
    {
        DsdDecimator decInt(2, 16, true);
        DsdDecimator decPlanar(2, 16, true);
        DsdDecimator decMsb(2, 16, false);

        std::vector<std::uint8_t> allOnes(512U * 2U, 0xFFU);
        std::vector<float> outOnes(decInt.maxOutputFrames(512U) * 2U);
        const std::size_t nOnes = decInt.processInterleaved(allOnes.data(), 512U, outOnes.data());
        CHECK(nOnes == 256U);
        for (std::size_t i = 0; i < nOnes * 2U; ++i) {
            CHECK(std::isfinite(outOnes[i]));
            CHECK(std::abs(outOnes[i]) < lastwave::audio::kSafetyCeiling);
            CHECK(std::abs(outOnes[i]) < 1.0F);
        }
        // Planar equivalence
        std::vector<std::uint8_t> ch0(512U, 0xFFU);
        std::vector<std::uint8_t> ch1(512U, 0xFFU);
        const std::uint8_t* planes[2]{ch0.data(), ch1.data()};
        std::vector<float> outPlanar(decPlanar.maxOutputFrames(512U) * 2U);
        const std::size_t nPlanar = decPlanar.processPlanar(planes, 512U, outPlanar.data());
        CHECK(nPlanar == nOnes);
        for (std::size_t i = 0; i < nOnes * 2U; ++i) {
            CHECK(std::abs(outPlanar[i] - outOnes[i]) < 1.0e-6F);
        }
        // MSB idle 0x55 near zero after warmup
        std::vector<std::uint8_t> idle(512U * 2U, 0x55U);
        std::vector<float> outIdle(decMsb.maxOutputFrames(512U) * 2U);
        const std::size_t nIdle = decMsb.processInterleaved(idle.data(), 512U, outIdle.data());
        CHECK(nIdle == 256U);
        CHECK(std::abs(outIdle[(nIdle - 1U) * 2U]) < 1.0e-4F);
    }
    std::printf("[PASS] testDsdDecimatorResponseAndStopband\n");
}

// ============================================================================
// 10. LockFreeRingBuffer SPSC TSan stress & PcmConverter edge cases
// ============================================================================
void testLockFreeRingBufferAndPcmConverter() {
    using lastwave::audio::LockFreeRingBuffer;
    using lastwave::audio::PcmConverter;
    using lastwave::audio::PcmFormat;

    // 10a. Ring buffer basic operations + SPSC TSan stress
    {
        LockFreeRingBuffer<std::uint32_t> ring(256U);
        std::array<std::uint32_t, 5> init{10, 20, 30, 40, 50};
        CHECK(ring.write(init.data(), init.size()) == 5U);
        CHECK(ring.availableToRead() == 5U);
        std::array<std::uint32_t, 3> peeked{};
        CHECK(ring.peek(peeked.data(), 3U) == 3U);
        CHECK(peeked[0] == 10U && peeked[2] == 30U);
        CHECK(ring.discard(2U) == 2U);
        CHECK(ring.availableToRead() == 3U);
        ring.clear();
        CHECK(ring.availableToRead() == 0U);

        constexpr std::uint32_t kTotal = 400000U;
        std::thread producer([&]() {
            std::uint32_t nextVal = 0U;
            std::array<std::uint32_t, 64> chunk{};
            while (nextVal < kTotal) {
                const std::size_t n = std::min<std::size_t>(
                    1U + (nextVal % 64U),
                    static_cast<std::size_t>(kTotal - nextVal));
                for (std::size_t i = 0; i < n; ++i) chunk[i] = nextVal + static_cast<std::uint32_t>(i);
                const std::size_t wrote = ring.write(chunk.data(), n);
                nextVal += static_cast<std::uint32_t>(wrote);
                if (wrote == 0U) std::this_thread::yield();
            }
        });
        std::thread consumer([&]() {
            std::uint32_t expected = 0U;
            std::array<std::uint32_t, 47> chunk{};
            while (expected < kTotal) {
                const std::size_t got = ring.read(chunk.data(), chunk.size());
                for (std::size_t i = 0; i < got; ++i) {
                    CHECK(chunk[i] == expected);
                    ++expected;
                }
                if (got == 0U) std::this_thread::yield();
            }
        });
        producer.join();
        consumer.join();
    }

    // 10b. PcmConverter edge cases (min/max, unaligned, NaN/Inf, in-place)
    {
        std::array<float, 4> out{};
        CHECK(!PcmConverter::toFloat(nullptr, 2, PcmFormat::Int16, out.data()));
        CHECK(!PcmConverter::toFloat(out.data(), 2, PcmFormat::Int16, nullptr));

        // Int16 min/max via unaligned pointer (+1 byte offset)
        std::array<std::uint8_t, 5> u16{};
        const std::int16_t min16 = -32768;
        const std::int16_t max16 = 32767;
        std::memcpy(u16.data() + 1, &min16, 2);
        std::memcpy(u16.data() + 3, &max16, 2);
        CHECK(PcmConverter::toFloat(u16.data() + 1, 2, PcmFormat::Int16, out.data()));
        CHECK(out[0] == -1.0F);
        CHECK(std::abs(out[1] - (32767.0F / 32768.0F)) < 1.0e-7F);

        // PackedInt24 (-8388608 and +8388607)
        const std::array<std::uint8_t, 6> i24{0x00, 0x00, 0x80, 0xFF, 0xFF, 0x7F};
        CHECK(PcmConverter::toFloat(i24.data(), 2, PcmFormat::PackedInt24, out.data()));
        CHECK(out[0] == -1.0F);
        CHECK(std::abs(out[1] - (8388607.0F / 8388608.0F)) < 1.0e-7F);

        // Int32 min/max unaligned
        std::array<std::uint8_t, 9> u32{};
        const std::int32_t min32 = std::numeric_limits<std::int32_t>::min();
        const std::int32_t max32 = std::numeric_limits<std::int32_t>::max();
        std::memcpy(u32.data() + 1, &min32, 4);
        std::memcpy(u32.data() + 5, &max32, 4);
        CHECK(PcmConverter::toFloat(u32.data() + 1, 2, PcmFormat::Int32, out.data()));
        CHECK(out[0] == -1.0F);
        CHECK(out[1] <= 1.0F && out[1] > 0.9999F);

        // Float32 NaN / +Inf / -Inf / >1.0 in-place (all non-finite map to 0.0F)
        out = {std::numeric_limits<float>::quiet_NaN(),
               std::numeric_limits<float>::infinity(),
               -std::numeric_limits<float>::infinity(),
               1.75F};
        CHECK(PcmConverter::toFloat(out.data(), 4, PcmFormat::Float32, out.data()));
        CHECK(out[0] == 0.0F && out[1] == 0.0F && out[2] == 0.0F && out[3] == 1.0F);
    }
    std::printf("[PASS] testLockFreeRingBufferAndPcmConverter\n");
}

// ============================================================================
// 11. DspProcessor setEqualizerPreampDb & stereo-linked lookahead limiter
// ============================================================================
void testDspProcessorPreampAndLookaheadLimiter() {
    clearGlobalParametricEq();
    using lastwave::audio::DspProcessor;

    // 11a. Preamp works independently with 15-band EQ off and Clarity off
    {
        DspProcessor dsp;
        dsp.setPeakProtectionEnabled(true);
        dsp.setStudioMasterClarity(false);
        dsp.setEqualizerPreampDb(-6.0F);
        dsp.configure(48000.0);

        constexpr std::size_t kSettle = 9600;
        constexpr std::size_t kMeas = 4800;
        std::vector<float> buf((kSettle + kMeas) * 2U);
        for (std::size_t n = 0; n < kSettle + kMeas; ++n) {
            const float s = 0.25F * std::sin(2.0F * 3.14159265F * 1000.0F * static_cast<float>(n) / 48000.0F);
            buf[n * 2U] = s;
            buf[n * 2U + 1U] = s;
        }
        dsp.process(buf.data(), static_cast<std::int32_t>(kSettle + kMeas), 2);
        const auto m = measureTone(buf.data(), kSettle, kMeas, 2U, 0U, 1000.0, 48000.0);
        const double gainDb = toDb(m.mag / 0.25);
        CHECK(std::abs(gainDb - (-6.0)) < 0.05);
    }

    // 11b. Lookahead limiter engages cleanly at kDspOutputCeiling without overshoot & preserves L/R ratio
    {
        DspProcessor dsp;
        dsp.setPeakProtectionEnabled(true);
        dsp.setEqualizerPreampDb(6.0F);  // +6 dB pushes 0.85 -> ~1.70
        dsp.configure(48000.0);

        std::vector<float> buf(4096 * 2U, 0.0F);
        for (std::size_t n = 512; n < 4096; ++n) {
            const float wave = std::sin(2.0F * 3.14159265F * 500.0F * static_cast<float>(n) / 48000.0F);
            buf[n * 2U] = 0.85F * wave;
            buf[n * 2U + 1U] = 0.425F * wave;
        }
        dsp.process(buf.data(), 4096, 2);
        for (std::size_t n = 0; n < 4096; ++n) {
            const float l = buf[n * 2U];
            const float r = buf[n * 2U + 1U];
            CHECK(std::isfinite(l) && std::isfinite(r));
            CHECK(std::abs(l) < lastwave::audio::kDspOutputCeiling);
            CHECK(std::abs(r) < lastwave::audio::kDspOutputCeiling);
            if (std::abs(r) > 0.05F) {
                const double lr = static_cast<double>(l) / static_cast<double>(r);
                CHECK(std::abs(lr - 2.0) < 0.01);
            }
        }
    }

    // 11c. Bit-perfect exact bypass
    {
        DspProcessor dsp;
        dsp.setStudioMasterClarity(true);
        dsp.setEqualizerPreampDb(-6.0F);
        dsp.setBitPerfect(true);
        dsp.configure(48000.0);
        std::array<float, 8> orig{0.125F, -0.5F, 0.75F, -0.99F, 0.0F, 0.33F, -0.44F, 0.88F};
        auto copy = orig;
        dsp.process(copy.data(), 4, 2);
        CHECK(copy == orig);
    }

    // 11d. Post-glide headroom settlement after rapid EQ change (equalizerHeadroomDirty_)
    {
        DspProcessor dsp;
        dsp.setPeakProtectionEnabled(false);
        dsp.configure(48000.0);

        std::array<float, DspProcessor::kEqualizerBandCount> gains{};
        gains[8] = 6.0F;  // 1000 Hz +6 dB
        dsp.setEqualizer(true, gains.data(), gains.size());

        // Step once (128 frames): starts countdown (1024) while gain is only ~23% settled.
        std::vector<float> step1(128 * 2U, 0.0F);
        dsp.process(step1.data(), 128, 2);

        // Run past 10 ms gain smoothing + 1024-frame headroom interval so dirty headroom commits.
        std::vector<float> settle(16384 * 2U, 0.0F);
        dsp.process(settle.data(), 16384, 2);

        // Measure 1000 Hz steady gain: +6.0 dB - max(0, 6.0 - 1.5) dB = +1.5 dB.
        std::vector<float> measBuf(4800 * 2U);
        for (std::size_t n = 0; n < 4800; ++n) {
            const float s = 0.2F * std::sin(2.0F * 3.14159265F * 1000.0F * static_cast<float>(n) / 48000.0F);
            measBuf[n * 2U] = s;
            measBuf[n * 2U + 1U] = s;
        }
        dsp.process(measBuf.data(), 4800, 2);
        const auto m = measureTone(measBuf.data(), 1200, 3600, 2U, 0U, 1000.0, 48000.0);
        CHECK(std::abs(toDb(m.mag / 0.2) - 1.5) < 0.1);
    }

    // 11e. ParametricEq high-Q negative shelf resonance protection stays below ceiling
    {
        using PEQ = lastwave::audio::ParametricEq;
        const std::int32_t type = PEQ::kLowShelf;
        const float freq = 200.0F;
        const float gain = -6.0F;
        const float q = 3.0F;  // resonant high-Q shelf produces > 0 dB transition overshoot
        const std::uint8_t on = 1U;
        PEQ::publish(true, 0.0F, &type, &freq, &gain, &q, &on, 1U);

        PEQ eq;
        eq.configure(48000.0, 2);
        std::vector<float> buf(4096 * 2U);
        for (std::size_t n = 0; n < 4096; ++n) {
            const float s = 0.95F * std::sin(2.0F * 3.14159265F * 280.0F * static_cast<float>(n) / 48000.0F);
            buf[n * 2U] = s;
            buf[n * 2U + 1U] = s;
        }
        CHECK(eq.process(buf.data(), 4096, 2));
        for (float v : buf) {
            CHECK(std::isfinite(v) && std::abs(v) < lastwave::audio::kSafetyCeiling);
        }
        clearGlobalParametricEq();
    }
    std::printf("[PASS] testDspProcessorPreampAndLookaheadLimiter\n");
}

// ============================================================================
// 12. SecretsHelper allowlist, cert policy, URL parser, and SHA-256/HMAC vectors
// ============================================================================
void testSecretsHelperAllowlistAndCrypto() {
    using namespace lastwave::secrets;

    CHECK(isAllowedCallerPackage("com.nexora.app"));
    CHECK(isAllowedCallerPackage("com.lastwave.app"));
    CHECK(isAllowedCallerPackage("com.tencent.qqmusic"));
    CHECK(!isAllowedCallerPackage(nullptr));
    CHECK(!isAllowedCallerPackage(""));
    CHECK(!isAllowedCallerPackage("com.evil.clone"));
    CHECK(!isAllowedCallerPackage("com.nexora.app.debug"));

    constexpr char kPlaceholder[] = "PLACEHOLDER_REPLACE_WITH_YOUR_CERT_SHA256";
    constexpr char kReleaseCert[] =
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    constexpr char kReleaseCertUpper[] =
        "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF";
    CHECK(isPlaceholderCertificate(kPlaceholder));
    CHECK(!isPlaceholderCertificate(kReleaseCert));

    // Dev fallback passes for all 3 official packages even in non-debuggable env
    CHECK(evaluateCallerPolicy("com.nexora.app", kPlaceholder, false, false, false) ==
          CallerPolicyResult::kAllowedDevPlaceholder);
    CHECK(evaluateCallerPolicy("com.lastwave.app", kPlaceholder, true, true, false) ==
          CallerPolicyResult::kAllowedDevPlaceholder);
    CHECK(evaluateCallerPolicy("com.tencent.qqmusic", kPlaceholder, false, false, false) ==
          CallerPolicyResult::kAllowedDevPlaceholder);
    // Unlisted package denied even with placeholder
    CHECK(evaluateCallerPolicy("com.unauthorized.app", kPlaceholder, true, false, true) ==
          CallerPolicyResult::kDeniedPackage);
    // Release cert enforcement
    CHECK(evaluateCallerPolicy("com.nexora.app", kReleaseCert, false, false, true) ==
          CallerPolicyResult::kAllowedReleaseCert);
    CHECK(evaluateCallerPolicy("com.nexora.app", kReleaseCert, false, false, false) ==
          CallerPolicyResult::kDeniedCertificate);
    CHECK(evaluateCallerPolicy("com.nexora.app", kReleaseCert, false, true, true) ==
          CallerPolicyResult::kDeniedDebugger);
    CHECK(evaluateCallerPolicy("com.nexora.app", kReleaseCert, true, true, true) ==
          CallerPolicyResult::kAllowedReleaseCert);

    CHECK(constantTimeCertHexEquals(kReleaseCert, kReleaseCertUpper));
    CHECK(!constantTimeCertHexEquals(kReleaseCert, "short"));

    std::string path, token;
    CHECK(parseAddonUrl("https://addon.example.com/v1/a/myToken123/stream?q=1", path, token));
    CHECK(path == "/v1/a/myToken123/stream");
    CHECK(token == "myToken123");
    CHECK(!parseAddonUrl("https://addon.example.com/health", path, token));

    // NIST FIPS 180-4 SHA-256("abc")
    const auto abcHash = crypto::sha256(reinterpret_cast<const std::uint8_t*>("abc"), 3U);
    const std::array<std::uint8_t, 32> expectedAbc{
        0xba, 0x78, 0x16, 0xbf, 0x8f, 0x01, 0xcf, 0xea,
        0x41, 0x41, 0x40, 0xde, 0x5d, 0xae, 0x22, 0x23,
        0xb0, 0x03, 0x61, 0xa3, 0x96, 0x17, 0x7a, 0x9c,
        0xb4, 0x10, 0xff, 0x61, 0xf2, 0x00, 0x15, 0xad,
    };
    CHECK(std::equal(abcHash.begin(), abcHash.end(), expectedAbc.begin()));

    // RFC 4231 Test Case 2: key = "Jefe", data = "what do ya want for nothing?"
    const char key[] = "Jefe";
    const char msg[] = "what do ya want for nothing?";
    const auto mac = crypto::hmacSha256(
        reinterpret_cast<const std::uint8_t*>(key), 4U,
        reinterpret_cast<const std::uint8_t*>(msg), 28U);
    const std::array<std::uint8_t, 32> expectedMac{
        0x5b, 0xdc, 0xc1, 0x46, 0xbf, 0x60, 0x75, 0x4e,
        0x6a, 0x04, 0x24, 0x26, 0x08, 0x95, 0x75, 0xc7,
        0x5a, 0x00, 0x3f, 0x08, 0x9d, 0x27, 0x39, 0x83,
        0x9d, 0xec, 0x58, 0xb9, 0x64, 0xec, 0x38, 0x43,
    };
    CHECK(std::equal(mac.begin(), mac.end(), expectedMac.begin()));
    std::printf("[PASS] testSecretsHelperAllowlistAndCrypto\n");
}

void testDspProcessorCrossfeedAndBypassBehavior() {
    lastwave::audio::DspProcessor dsp;
    constexpr double kSr = 48000.0;
    dsp.setPeakProtectionEnabled(true);
    dsp.setStudioMasterClarity(false);
    dsp.setEqualizer(false, nullptr, 0);
    dsp.setCrossfeedEnabled(true);
    dsp.configure(kSr);

    // 1. Hard-panned low-frequency sine in Left must feed attenuated low-passed energy to Right.
    std::vector<float> hardLeft(4800U * 2U, 0.0F);
    for (std::size_t n = 0; n < 4800U; ++n) {
        hardLeft[2U * n] = static_cast<float>(0.5 * std::sin(2.0 * kPi * 150.0 * static_cast<double>(n) / kSr));
    }
    dsp.process(hardLeft.data(), 4800, 2);
    double rmsLeftLow = 0.0;
    double rmsRightLow = 0.0;
    for (std::size_t n = 2400U; n < 4800U; ++n) {
        rmsLeftLow += hardLeft[2U * n] * hardLeft[2U * n];
        rmsRightLow += hardLeft[2U * n + 1U] * hardLeft[2U * n + 1U];
    }
    rmsLeftLow = std::sqrt(rmsLeftLow / 2400.0);
    rmsRightLow = std::sqrt(rmsRightLow / 2400.0);
    CHECK(rmsRightLow > 0.10);
    CHECK(rmsRightLow < rmsLeftLow);

    // 2. High-frequency (5 kHz) hard-panned signal must crossfeed far less than 150 Hz.
    dsp.reset();
    std::vector<float> hardHigh(4800U * 2U, 0.0F);
    for (std::size_t n = 0; n < 4800U; ++n) {
        hardHigh[2U * n] = static_cast<float>(0.5 * std::sin(2.0 * kPi * 5000.0 * static_cast<double>(n) / kSr));
    }
    dsp.process(hardHigh.data(), 4800, 2);
    double rmsLeftHigh = 0.0;
    double rmsRightHigh = 0.0;
    for (std::size_t n = 2400U; n < 4800U; ++n) {
        rmsLeftHigh += hardHigh[2U * n] * hardHigh[2U * n];
        rmsRightHigh += hardHigh[2U * n + 1U] * hardHigh[2U * n + 1U];
    }
    rmsLeftHigh = std::sqrt(rmsLeftHigh / 2400.0);
    rmsRightHigh = std::sqrt(rmsRightHigh / 2400.0);
    CHECK((rmsRightHigh / rmsLeftHigh) < (rmsRightLow / rmsLeftLow) * 0.4);

    // 3. Stereo-identical DC / very low frequency mono preserves unity amplitude (~1.0).
    dsp.reset();
    std::vector<float> monoLow(9600U * 2U, 0.0F);
    for (std::size_t n = 0; n < 9600U; ++n) {
        const float sample = static_cast<float>(0.5 * std::sin(2.0 * kPi * 80.0 * static_cast<double>(n) / kSr));
        monoLow[2U * n] = sample;
        monoLow[2U * n + 1U] = sample;
    }
    dsp.process(monoLow.data(), 9600, 2);
    double monoOutPeak = 0.0;
    for (std::size_t n = 4800U; n < 9600U; ++n) {
        monoOutPeak = std::max(monoOutPeak, static_cast<double>(std::abs(monoLow[2U * n])));
        CHECK(std::abs(monoLow[2U * n] - monoLow[2U * n + 1U]) < 1.0e-5F);
    }
    CHECK(std::abs(monoOutPeak - 0.5) < 0.02);

    // 4. Spatial bypass (e.g., 8D/16D mode) smoothly suppresses crossfeed without state leak.
    dsp.reset();
    std::vector<float> warmupBuf(4800U * 2U, 0.0F);
    for (std::size_t n = 0; n < 4800U; ++n) {
        warmupBuf[2U * n] = static_cast<float>(0.5 * std::sin(2.0 * kPi * 200.0 * static_cast<double>(n) / kSr));
    }
    dsp.process(warmupBuf.data(), 4800, 2);
    dsp.setCrossfeedSpatialBypass(true);
    std::vector<float> bypassBuf(4800U * 2U, 0.0F);
    for (std::size_t n = 0; n < 4800U; ++n) {
        bypassBuf[2U * n] = static_cast<float>(0.5 * std::sin(2.0 * kPi * 200.0 * static_cast<double>(n) / kSr));
    }
    dsp.process(bypassBuf.data(), 4800, 2);
    double leakAfterRamp = 0.0;
    for (std::size_t n = 3600U; n < 4800U; ++n) {
        leakAfterRamp = std::max(leakAfterRamp, static_cast<double>(std::abs(bypassBuf[2U * n + 1U])));
    }
    CHECK(leakAfterRamp < 1.0e-5);

    // 5. Restoring spatial bypass re-enables crossfeed, and Bit-Perfect bypasses immediately.
    dsp.setCrossfeedSpatialBypass(false);
    std::vector<float> restoredBuf(4800U * 2U, 0.0F);
    for (std::size_t n = 0; n < 4800U; ++n) {
        restoredBuf[2U * n] = static_cast<float>(0.5 * std::sin(2.0 * kPi * 200.0 * static_cast<double>(n) / kSr));
    }
    dsp.process(restoredBuf.data(), 4800, 2);
    CHECK(std::abs(restoredBuf[2U * 4000U + 1U]) > 0.05F);

    dsp.setBitPerfect(true);
    std::vector<float> bitPerfectBuf{0.4F, 0.0F, -0.4F, 0.0F};
    const std::vector<float> bitPerfectExpected = bitPerfectBuf;
    dsp.process(bitPerfectBuf.data(), 2, 2);
    CHECK(std::equal(bitPerfectBuf.begin(), bitPerfectBuf.end(), bitPerfectExpected.begin()));

    std::printf("[PASS] testDspProcessorCrossfeedAndBypassBehavior\n");
}

}  // namespace

int main() {
    testSoftLimiterSweepAndEdgeCases();
    testDspProcessorMonoBassLr4PhaseAndFlatness();
    testAirExciterMonotonicity();
    testClarityConfigureVsApplyTrimParity();
    testClarityDeactivateZeroLeakClearing();
    testParametricEqConstantQRbjAccuracy();
    testParametricEqSmoothingFadeAndConcurrency();
    testParametricEqPcmPrecisionDitherAndLimiter();
    testDsdDecimatorResponseAndStopband();
    testLockFreeRingBufferAndPcmConverter();
    testDspProcessorPreampAndLookaheadLimiter();
    testSecretsHelperAllowlistAndCrypto();
    testDspProcessorCrossfeedAndBypassBehavior();

    if (gFailures != 0) {
        std::fprintf(stderr, "TOTAL FAILURES: %d\n", gFailures);
        return 1;
    }
    std::printf("ALL 13 HOST C++20 DSP TEST SUITES PASSED (0 FAILURES).\n");
    return 0;
}
