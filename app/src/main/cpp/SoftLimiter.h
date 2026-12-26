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

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace lastwave::audio {

// -0.915 dBFS soft-knee start, -0.1 dBFS strict safety ceiling.
inline constexpr float kSafetySoftKneeThreshold = 0.90F;
inline constexpr float kSafetyCeiling = 0.9885531F;

// -1.5 dBFS soft-knee start, -0.5 dBFS output ceiling for DspProcessor.
inline constexpr float kDspSoftKneeThreshold = 0.841395141F;
inline constexpr float kDspOutputCeiling = 0.944060876F;

[[nodiscard]] inline double flushDenormal(double value) noexcept {
    if (!std::isfinite(value) || std::fabs(value) < 1.0e-20) {
        return 0.0;
    }
    return value;
}

[[nodiscard]] inline float flushDenormal(float value) noexcept {
    if (!std::isfinite(value) || std::fabs(value) < 1.0e-20F) {
        return 0.0F;
    }
    return value;
}

/**
 * C2-continuous, strictly monotonic soft limiter.
 *
 * Returns 0 for non-finite inputs, exact input for |x| <= threshold, and a
 * hyperbolic-tangent knee above threshold strictly bounded by |y| < ceiling.
 */
[[nodiscard]] inline double applySoftLimit(
    double x,
    double threshold,
    double ceiling) noexcept {
    if (!std::isfinite(x) || !(ceiling > 0.0)) {
        return 0.0;
    }
    const double safeCeiling = std::min(ceiling, 1.0);
    const double maxOut = std::nextafter(safeCeiling, 0.0);
    const double safeThreshold = std::clamp(threshold, 0.0, maxOut);
    const double absX = std::fabs(x);
    if (absX <= safeThreshold) {
        return x;
    }
    const double range = safeCeiling - safeThreshold;
    if (!(range > 0.0)) {
        return std::copysign(maxOut, x);
    }
    const double u = (absX - safeThreshold) / range;
    const double limited = std::min(safeThreshold + range * std::tanh(u), maxOut);
    return std::copysign(limited, x);
}

[[nodiscard]] inline float applySoftLimit(
    float x,
    float threshold,
    float ceiling) noexcept {
    if (!std::isfinite(x) || !(ceiling > 0.0F)) {
        return 0.0F;
    }
    const float safeCeiling = std::min(ceiling, 1.0F);
    const float maxOut = std::nextafter(safeCeiling, 0.0F);
    const float safeThreshold = std::clamp(threshold, 0.0F, maxOut);
    const float absX = std::fabs(x);
    if (absX <= safeThreshold) {
        return x;
    }
    const double dThreshold = static_cast<double>(safeThreshold);
    const double dRange = static_cast<double>(safeCeiling) - dThreshold;
    if (!(dRange > 0.0)) {
        return std::copysign(maxOut, x);
    }
    const double u = (static_cast<double>(absX) - dThreshold) / dRange;
    const double limited = dThreshold + dRange * std::tanh(u);
    const float out = std::min(static_cast<float>(limited), maxOut);
    return std::copysign(out, x);
}

/**
 * Strictly monotonic, bounded harmonic saturator for the air exciter.
 * Replaces x - 0.15 * x^3, which folded back past |x| = 1.49.
 */
[[nodiscard]] inline float applyAirExciter(float x) noexcept {
    if (!std::isfinite(x)) {
        return 0.0F;
    }
    return static_cast<float>(std::tanh(static_cast<double>(x)));
}

[[nodiscard]] inline std::uint32_t nextXorShift32(std::uint32_t& state) noexcept {
    std::uint32_t x = state == 0U ? 0x9E3779B9U : state;
    x ^= x << 13U;
    x ^= x >> 17U;
    x ^= x << 5U;
    state = x;
    return x;
}

/**
 * Triangular PDF dither in [-1, +1) LSB from two independent uniform
 * samples in [-0.5, +0.5) LSB (zero mean, variance 1/6 LSB^2).
 */
[[nodiscard]] inline double tpdfDitherLsb(std::uint32_t& state) noexcept {
    constexpr double kInv24 = 1.0 / 16777216.0;
    const double u1 = static_cast<double>(nextXorShift32(state) >> 8U) * kInv24 - 0.5;
    const double u2 = static_cast<double>(nextXorShift32(state) >> 8U) * kInv24 - 0.5;
    return u1 + u2;
}

}  // namespace lastwave::audio
