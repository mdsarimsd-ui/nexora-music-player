/*
 * Copyright (C) 2026 LastWave Authors (https://github.com/Clash-Projects/LastWave-Native)
 *
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * This file is part of Nexora.
 *
 * Nexora is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 *
 * Nexora is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Nexora. If not, see <https://www.gnu.org/licenses/>.
 */

#pragma once

#include "SoftLimiter.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>

namespace lastwave::audio {

/**
 * Parametric equalizer (AutoEQ / manual PEQ).
 *
 * One process-wide configuration is published from the control thread
 * ([publish]) and picked up lock-free by every instance on its next block:
 * the native DSP chain (mixer / converter paths) and the in-place processor
 * the Kotlin sink runs on the direct routes (USB exclusive, internal direct,
 * bit-perfect AudioTrack). Each instance owns its own filter state and
 * rebuilds coefficients when the configuration revision or its sample rate
 * changes. Filter state is kept across coefficient changes so edits do not
 * reset the signal.
 */
class ParametricEq final {
public:
    static constexpr std::size_t kMaxFilters = 20;
    static constexpr std::size_t kMaxChannels = 2;

    enum FilterType : std::int32_t {
        kPeaking = 0,
        kLowShelf = 1,
        kHighShelf = 2,
        kLowPass = 3,
        kHighPass = 4,
    };

    // PCM encodings accepted by processPcm (same values as Kotlin's
    // NativePcmEncoding: 16-bit, packed 24-bit, 32-bit int, float).
    static constexpr std::int32_t kPcm16 = 0;
    static constexpr std::int32_t kPcm24Packed = 1;
    static constexpr std::int32_t kPcm32 = 2;
    static constexpr std::int32_t kPcmFloat = 3;

    /** Control thread. Arrays hold [count] entries; count is clamped to kMaxFilters. */
    static void publish(
        bool enabled,
        float preampDb,
        const std::int32_t* types,
        const float* frequenciesHz,
        const float* gainsDb,
        const float* qs,
        const std::uint8_t* filterEnabled,
        std::size_t count) noexcept;

    /** True when a published, enabled configuration has at least one active filter or a preamp. */
    static bool isEngaged() noexcept;

    void configure(double sampleRate, std::int32_t channels) noexcept;
    void reset() noexcept;

    /**
     * Float interleaved, in place. Returns true when the EQ was applied
     * (false = disabled, nothing touched).
     */
    bool process(float* interleaved, std::int32_t frameCount, std::int32_t channelCount) noexcept;

    /**
     * Integer / float PCM in its own packing, in place (direct routes).
     * 16-bit and packed 24-bit output receive TPDF dither; 32-bit int runs
     * end-to-end in double precision. Returns true when applied.
     */
    bool processPcm(std::uint8_t* data, std::size_t byteCount, std::int32_t encoding) noexcept;

    /** Magnitude in dB of the published configuration at [frequency] (preamp included). */
    static double responseDb(double sampleRate, double frequency) noexcept;

private:
    struct Coefficients final {
        double b0{1.0};
        double b1{0.0};
        double b2{0.0};
        double a1{0.0};
        double a2{0.0};
    };

    struct Spec final {
        std::int32_t type{kPeaking};
        double frequency{1000.0};
        double gainDb{0.0};
        double q{0.707};
    };

    static Coefficients design(const Spec& spec, double sampleRate) noexcept;
    static double magnitude(const Coefficients& c, double sampleRate, double frequency) noexcept;
    void updateRateConstants() noexcept;
    void syncConfiguration() noexcept;

    // Runs active biquads for one sample on [channel] in full double precision.
    // Fade counters and preamp smoothing are advanced once per frame in the
    // caller so L/R never skew and smoothing is sample-rate & channel invariant.
    [[nodiscard]] inline double tickDouble(double input, std::size_t channel) const noexcept = delete;

    inline double processSample(double input, std::size_t channel) noexcept {
        double value = std::isfinite(input) ? input : 0.0;
        for (std::size_t i = 0; i < kMaxFilters; ++i) {
            if (!slotEngaged_[i]) continue;
            const Coefficients* c = &coefficients_[i];
            Coefficients blended;
            if (coefficientFadeRemaining_[i] > 0) {
                const double t =
                    static_cast<double>(coefficientFadeTotal_ - coefficientFadeRemaining_[i]) /
                    static_cast<double>(coefficientFadeTotal_);
                blended.b0 = prevCoefficients_[i].b0 + (coefficients_[i].b0 - prevCoefficients_[i].b0) * t;
                blended.b1 = prevCoefficients_[i].b1 + (coefficients_[i].b1 - prevCoefficients_[i].b1) * t;
                blended.b2 = prevCoefficients_[i].b2 + (coefficients_[i].b2 - prevCoefficients_[i].b2) * t;
                blended.a1 = prevCoefficients_[i].a1 + (coefficients_[i].a1 - prevCoefficients_[i].a1) * t;
                blended.a2 = prevCoefficients_[i].a2 + (coefficients_[i].a2 - prevCoefficients_[i].a2) * t;
                c = &blended;
            }
            const Coefficients& cf = *c;
            double& z1 = z1_[i][channel];
            double& z2 = z2_[i][channel];
            const double out = cf.b0 * value + z1;
            z1 = cf.b1 * value - cf.a1 * out + z2;
            z2 = cf.b2 * value - cf.a2 * out;
            value = out;
        }
        return value * smoothPreampGain_;
    }

    inline void advanceFrameState() noexcept {
        bool anyEngaged = false;
        for (std::size_t i = 0; i < kMaxFilters; ++i) {
            if (!slotEngaged_[i]) continue;
            if (coefficientFadeRemaining_[i] > 0) {
                --coefficientFadeRemaining_[i];
                if (coefficientFadeRemaining_[i] == 0 && !slotTargetActive_[i]) {
                    slotEngaged_[i] = false;
                    z1_[i].fill(0.0);
                    z2_[i].fill(0.0);
                    prevCoefficients_[i] = Coefficients{};
                    coefficients_[i] = Coefficients{};
                    continue;
                }
            }
            anyEngaged = true;
        }
        hasEngagedFilters_ = anyEngaged;
        smoothPreampGain_ += preampSmoothCoef_ * (preampGain_ - smoothPreampGain_);
        if (std::abs(preampGain_ - smoothPreampGain_) < 1.0e-9) {
            smoothPreampGain_ = preampGain_;
        }
    }

    /**
     * Stereo-linked output limiter. Computes shared gain reduction from
     * max(|L|, |R|) so stereo imaging never pulls toward the quieter channel,
     * followed by C2 soft limiting below kLimiterCeiling.
     */
    inline void limitFrame(double& left, double& right, std::size_t channels) noexcept {
        if (!std::isfinite(left)) left = 0.0;
        if (!std::isfinite(right)) right = 0.0;
        if (!limiterEnabled_) return;
        const double peak = channels == 2U
            ? std::max(std::abs(left), std::abs(right))
            : std::abs(left);
        const double envCoef =
            peak > limiterEnv_ ? limiterAttackCoef_ : limiterReleaseCoef_;
        limiterEnv_ = envCoef * limiterEnv_ + (1.0 - envCoef) * peak;
        double target = 1.0;
        if (limiterEnv_ > kLimiterThreshold) {
            target = (kLimiterThreshold + (limiterEnv_ - kLimiterThreshold) / kLimiterRatio) /
                limiterEnv_;
        }
        const double gainCoef =
            target < limiterGain_ ? limiterAttackCoef_ : limiterReleaseCoef_;
        limiterGain_ = gainCoef * limiterGain_ + (1.0 - gainCoef) * target;
        const double preScaledL = left * limiterGain_;
        const double preScaledR = right * limiterGain_;
        const double postPeak = channels == 2U
            ? std::max(std::abs(preScaledL), std::abs(preScaledR))
            : std::abs(preScaledL);
        double softGain = 1.0;
        if (postPeak > kLimiterThreshold) {
            softGain = applySoftLimit(postPeak, kLimiterThreshold, kLimiterCeiling) / postPeak;
        }
        const double maxOut = std::nextafter(kLimiterCeiling, 0.0);
        left = std::clamp(preScaledL * softGain, -maxOut, maxOut);
        if (channels == 2U) {
            right = std::clamp(preScaledR * softGain, -maxOut, maxOut);
        }
    }

    inline void settleStates(std::size_t channels) noexcept {
        for (std::size_t i = 0; i < kMaxFilters; ++i) {
            if (!slotEngaged_[i]) continue;
            for (std::size_t ch = 0; ch < channels; ++ch) {
                if (!std::isfinite(z1_[i][ch]) || !std::isfinite(z2_[i][ch])) {
                    z1_[i][ch] = 0.0;
                    z2_[i][ch] = 0.0;
                } else {
                    z1_[i][ch] = flushDenormal(z1_[i][ch]);
                    z2_[i][ch] = flushDenormal(z2_[i][ch]);
                }
            }
        }
    }

    double sampleRate_{48000.0};
    std::int32_t channels_{2};
    std::uint64_t appliedRevision_{0xFFFFFFFFFFFFFFFFULL};
    double appliedSampleRate_{0.0};
    bool enabled_{false};
    double preampGain_{1.0};
    bool hasEngagedFilters_{false};
    std::array<bool, kMaxFilters> slotTargetActive_{};
    std::array<bool, kMaxFilters> slotEngaged_{};
    std::array<Coefficients, kMaxFilters> coefficients_{};
    // Click-free editing: previous coefficients and fade countdown for each
    // fixed 1-to-1 slot while processSample() glides between them.
    std::array<Coefficients, kMaxFilters> prevCoefficients_{};
    std::array<std::int32_t, kMaxFilters> coefficientFadeRemaining_{};
    std::int32_t coefficientFadeTotal_{960};
    double smoothPreampGain_{1.0};
    double preampSmoothCoef_{0.00138793};  // 1 - exp(-1 / (0.015 * 48000))
    std::array<std::array<double, kMaxChannels>, kMaxFilters> z1_{};
    std::array<std::array<double, kMaxChannels>, kMaxFilters> z2_{};
    std::uint32_t ditherState_{0x12345678U};

    // Stereo-linked output limiter state.
    static constexpr double kLimiterThreshold = 0.891;  // ~ -1.0 dBFS soft-knee point
    static constexpr double kLimiterRatio = 12.0;
    static constexpr double kLimiterCeiling = static_cast<double>(kSafetyCeiling);  // -0.1 dBFS (< 1.0)
    bool limiterEnabled_{false};
    double limiterAttackCoef_{0.97938};
    double limiterReleaseCoef_{0.999826};
    double limiterEnv_{0.0};
    double limiterGain_{1.0};
};

}  // namespace lastwave::audio
