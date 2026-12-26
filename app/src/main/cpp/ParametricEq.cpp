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

#include "ParametricEq.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstring>
#include <mutex>

namespace lastwave::audio {
namespace {

constexpr double kPi = 3.1415926535897932384626433832795;
constexpr std::size_t kConfigSlots = 16;

struct ConfigSlot final {
    std::atomic<std::uint64_t> stamp{0};
    std::atomic<bool> enabled{false};
    std::atomic<float> preampDb{0.0F};
    std::atomic<std::int32_t> count{0};
    std::array<std::atomic<std::int32_t>, ParametricEq::kMaxFilters> types{};
    std::array<std::atomic<float>, ParametricEq::kMaxFilters> frequencies{};
    std::array<std::atomic<float>, ParametricEq::kMaxFilters> gains{};
    std::array<std::atomic<float>, ParametricEq::kMaxFilters> qs{};
    std::array<std::atomic<std::uint8_t>, ParametricEq::kMaxFilters> filterOn{};
};

// Multi-slot seqlock ring of atomic fields: serialized on the writer side via
// publishMutex(), wait-free/lock-free consistent snapshots on audio threads with
// zero torn reads and zero data races.
struct SharedConfig final {
    std::atomic<std::uint64_t> activeSequence{0};
    std::array<ConfigSlot, kConfigSlots> slots{};
};

struct ConfigSnapshot final {
    std::uint64_t revision{0};
    bool enabled{false};
    float preampDb{0.0F};
    std::size_t count{0};
    std::array<std::int32_t, ParametricEq::kMaxFilters> types{};
    std::array<float, ParametricEq::kMaxFilters> frequencies{};
    std::array<float, ParametricEq::kMaxFilters> gains{};
    std::array<float, ParametricEq::kMaxFilters> qs{};
    std::array<bool, ParametricEq::kMaxFilters> filterOn{};
};

SharedConfig& shared() {
    static SharedConfig config;
    return config;
}

std::mutex& publishMutex() {
    static std::mutex mutex;
    return mutex;
}

void readSnapshot(ConfigSnapshot& out) noexcept {
    auto& config = shared();
    for (;;) {
        const std::uint64_t seq = config.activeSequence.load(std::memory_order_acquire);
        if (seq == 0ULL) {
            out = ConfigSnapshot{};
            return;
        }
        const ConfigSlot& slot = config.slots[seq % kConfigSlots];
        const std::uint64_t s1 = slot.stamp.load(std::memory_order_seq_cst);
        if ((s1 & 1ULL) != 0ULL || s1 != seq * 2ULL) continue;

        out.revision = seq;
        out.enabled = slot.enabled.load(std::memory_order_seq_cst);
        out.preampDb = slot.preampDb.load(std::memory_order_seq_cst);
        const std::int32_t rawCount = slot.count.load(std::memory_order_seq_cst);
        out.count = std::min(
            static_cast<std::size_t>(std::max<std::int32_t>(0, rawCount)),
            ParametricEq::kMaxFilters);
        for (std::size_t i = 0; i < out.count; ++i) {
            out.types[i] = slot.types[i].load(std::memory_order_seq_cst);
            out.frequencies[i] = slot.frequencies[i].load(std::memory_order_seq_cst);
            out.gains[i] = slot.gains[i].load(std::memory_order_seq_cst);
            out.qs[i] = slot.qs[i].load(std::memory_order_seq_cst);
            out.filterOn[i] = slot.filterOn[i].load(std::memory_order_seq_cst) != 0U;
        }
        const std::uint64_t s2 = slot.stamp.load(std::memory_order_seq_cst);
        if (s1 == s2 && config.activeSequence.load(std::memory_order_acquire) == seq) {
            return;
        }
    }
}

double clampCenterFrequency(double sampleRate, double frequency) noexcept {
    return std::clamp(frequency, 10.0, sampleRate * 0.49);
}

double clampProbeFrequency(double sampleRate, double frequency) noexcept {
    return std::clamp(frequency, 1.0, sampleRate * 0.49);
}

float sanitize(float value, float low, float high, float fallback) noexcept {
    if (!std::isfinite(value)) return fallback;
    return std::clamp(value, low, high);
}

inline std::int32_t readInt24(const std::uint8_t* p) noexcept {
    const std::uint32_t raw = static_cast<std::uint32_t>(p[0]) |
        (static_cast<std::uint32_t>(p[1]) << 8U) |
        (static_cast<std::uint32_t>(p[2]) << 16U) |
        ((p[2] & 0x80U) != 0U ? 0xFF000000U : 0U);
    std::int32_t value;
    std::memcpy(&value, &raw, sizeof(value));
    return value;
}

inline void writeInt24(std::uint8_t* p, std::int32_t value) noexcept {
    const auto u = static_cast<std::uint32_t>(value);
    p[0] = static_cast<std::uint8_t>(u & 0xFFU);
    p[1] = static_cast<std::uint8_t>((u >> 8U) & 0xFFU);
    p[2] = static_cast<std::uint8_t>((u >> 16U) & 0xFFU);
}

}  // namespace

void ParametricEq::publish(
    bool enabled,
    float preampDb,
    const std::int32_t* types,
    const float* frequenciesHz,
    const float* gainsDb,
    const float* qs,
    const std::uint8_t* filterEnabled,
    std::size_t count) noexcept {
    std::lock_guard<std::mutex> lock(publishMutex());
    auto& config = shared();
    const std::uint64_t nextSeq = config.activeSequence.load(std::memory_order_relaxed) + 1ULL;
    ConfigSlot& slot = config.slots[nextSeq % kConfigSlots];

    slot.stamp.store(nextSeq * 2ULL - 1ULL, std::memory_order_seq_cst);

    const std::size_t safeCount = (types == nullptr || frequenciesHz == nullptr ||
        gainsDb == nullptr || qs == nullptr) ? 0U : std::min(count, kMaxFilters);
    for (std::size_t i = 0; i < safeCount; ++i) {
        const std::int32_t type = (types[i] >= kPeaking && types[i] <= kHighPass) ? types[i] : kPeaking;
        slot.types[i].store(type, std::memory_order_seq_cst);
        slot.frequencies[i].store(sanitize(frequenciesHz[i], 10.0F, 40000.0F, 1000.0F), std::memory_order_seq_cst);
        slot.gains[i].store(sanitize(gainsDb[i], -30.0F, 30.0F, 0.0F), std::memory_order_seq_cst);
        slot.qs[i].store(sanitize(qs[i], 0.05F, 30.0F, 0.707F), std::memory_order_seq_cst);
        slot.filterOn[i].store(
            (filterEnabled == nullptr || filterEnabled[i] != 0U) ? 1U : 0U,
            std::memory_order_seq_cst);
    }
    slot.count.store(static_cast<std::int32_t>(safeCount), std::memory_order_seq_cst);
    slot.preampDb.store(sanitize(preampDb, -40.0F, 20.0F, 0.0F), std::memory_order_seq_cst);
    slot.enabled.store(enabled, std::memory_order_seq_cst);

    slot.stamp.store(nextSeq * 2ULL, std::memory_order_seq_cst);
    config.activeSequence.store(nextSeq, std::memory_order_release);
}

bool ParametricEq::isEngaged() noexcept {
    ConfigSnapshot snap;
    readSnapshot(snap);
    if (!snap.enabled) return false;
    if (std::abs(snap.preampDb) >= 0.001F) return true;
    for (std::size_t i = 0; i < snap.count && i < kMaxFilters; ++i) {
        if (!snap.filterOn[i]) continue;
        const auto type = snap.types[i];
        if (type == kLowPass || type == kHighPass) return true;
        if (std::abs(snap.gains[i]) >= 0.001F) return true;
    }
    return false;
}

void ParametricEq::updateRateConstants() noexcept {
    limiterAttackCoef_ = std::exp(-1.0 / std::max(1.0, 0.001 * sampleRate_));
    limiterReleaseCoef_ = std::exp(-1.0 / std::max(1.0, 0.12 * sampleRate_));
    preampSmoothCoef_ = std::clamp(
        1.0 - std::exp(-1.0 / std::max(1.0, 0.015 * sampleRate_)),
        1.0e-5,
        1.0);
    coefficientFadeTotal_ = std::clamp(
        static_cast<std::int32_t>(std::llround(0.02 * sampleRate_)),
        64,
        4800);
}

void ParametricEq::configure(double sampleRate, std::int32_t channels) noexcept {
    sampleRate_ = std::max(sampleRate, 8000.0);
    channels_ = std::clamp<std::int32_t>(channels, 1, static_cast<std::int32_t>(kMaxChannels));
    updateRateConstants();
    appliedRevision_ = 0xFFFFFFFFFFFFFFFFULL;
    appliedSampleRate_ = 0.0;
    reset();
    syncConfiguration();
    smoothPreampGain_ = preampGain_;
}

void ParametricEq::reset() noexcept {
    for (auto& state : z1_) state.fill(0.0);
    for (auto& state : z2_) state.fill(0.0);
    for (std::size_t i = 0; i < kMaxFilters; ++i) {
        if (!slotTargetActive_[i]) {
            slotEngaged_[i] = false;
            prevCoefficients_[i] = Coefficients{};
            coefficients_[i] = Coefficients{};
        }
    }
    coefficientFadeRemaining_.fill(0);
    hasEngagedFilters_ = std::any_of(slotTargetActive_.begin(), slotTargetActive_.end(), [](bool v) { return v; });
    limiterEnv_ = 0.0;
    limiterGain_ = 1.0;
}

void ParametricEq::syncConfiguration() noexcept {
    const std::uint64_t latestRevision = shared().activeSequence.load(std::memory_order_acquire);
    const bool sampleRateChanged = (appliedSampleRate_ != sampleRate_);
    if (latestRevision == appliedRevision_ && !sampleRateChanged) return;

    if (sampleRateChanged) {
        updateRateConstants();
    }

    ConfigSnapshot snap;
    readSnapshot(snap);
    appliedRevision_ = snap.revision;
    appliedSampleRate_ = sampleRate_;

    enabled_ = snap.enabled;
    preampGain_ = snap.enabled
        ? std::pow(10.0, static_cast<double>(snap.preampDb) / 20.0)
        : 1.0;

    bool anyEngaged = false;
    bool needsLimiter = (snap.enabled && snap.preampDb > 0.001F);

    for (std::size_t i = 0; i < kMaxFilters; ++i) {
        bool targetActive = false;
        Coefficients next{};
        if (snap.enabled && i < snap.count && snap.filterOn[i]) {
            Spec spec;
            spec.type = snap.types[i];
            spec.frequency = static_cast<double>(snap.frequencies[i]);
            spec.gainDb = static_cast<double>(snap.gains[i]);
            spec.q = static_cast<double>(snap.qs[i]);
            const bool passFilter = spec.type == kLowPass || spec.type == kHighPass;
            if ((passFilter || std::abs(spec.gainDb) >= 0.001) && spec.frequency < sampleRate_ * 0.49) {
                targetActive = true;
                next = design(spec, sampleRate_);
                if (passFilter || spec.gainDb > 0.001 ||
                    ((spec.type == kLowShelf || spec.type == kHighShelf) && spec.q > 0.71)) {
                    needsLimiter = true;
                }
            }
        }

        if (sampleRateChanged) {
            z1_[i].fill(0.0);
            z2_[i].fill(0.0);
            slotTargetActive_[i] = targetActive;
            slotEngaged_[i] = targetActive;
            coefficients_[i] = next;
            prevCoefficients_[i] = next;
            coefficientFadeRemaining_[i] = 0;
            anyEngaged = anyEngaged || targetActive;
            continue;
        }

        if (!slotEngaged_[i] && !targetActive) {
            slotTargetActive_[i] = false;
            continue;
        }

        Coefficients current = coefficients_[i];
        if (coefficientFadeRemaining_[i] > 0) {
            const double t =
                static_cast<double>(coefficientFadeTotal_ - coefficientFadeRemaining_[i]) /
                static_cast<double>(coefficientFadeTotal_);
            current.b0 = prevCoefficients_[i].b0 + (coefficients_[i].b0 - prevCoefficients_[i].b0) * t;
            current.b1 = prevCoefficients_[i].b1 + (coefficients_[i].b1 - prevCoefficients_[i].b1) * t;
            current.b2 = prevCoefficients_[i].b2 + (coefficients_[i].b2 - prevCoefficients_[i].b2) * t;
            current.a1 = prevCoefficients_[i].a1 + (coefficients_[i].a1 - prevCoefficients_[i].a1) * t;
            current.a2 = prevCoefficients_[i].a2 + (coefficients_[i].a2 - prevCoefficients_[i].a2) * t;
        }

        if (!slotEngaged_[i] && targetActive) {
            z1_[i].fill(0.0);
            z2_[i].fill(0.0);
            current = Coefficients{};
        }

        slotTargetActive_[i] = targetActive;
        slotEngaged_[i] = true;
        if (std::abs(current.b0 - next.b0) > 1.0e-9 ||
            std::abs(current.b1 - next.b1) > 1.0e-9 ||
            std::abs(current.b2 - next.b2) > 1.0e-9 ||
            std::abs(current.a1 - next.a1) > 1.0e-9 ||
            std::abs(current.a2 - next.a2) > 1.0e-9) {
            prevCoefficients_[i] = current;
            coefficientFadeRemaining_[i] = coefficientFadeTotal_;
        }
        coefficients_[i] = next;
        anyEngaged = true;
    }

    hasEngagedFilters_ = anyEngaged;
    limiterEnabled_ = needsLimiter || anyEngaged;
}

bool ParametricEq::process(float* samples, std::int32_t frameCount, std::int32_t channelCount) noexcept {
    if (samples == nullptr || frameCount <= 0 || channelCount < 1 ||
        channelCount > static_cast<std::int32_t>(kMaxChannels)) {
        return false;
    }
    syncConfiguration();
    const bool preampStepping = std::abs(smoothPreampGain_ - preampGain_) >= 1.0e-9;
    const bool preampActive = std::abs(preampGain_ - 1.0) >= 1.0e-6 ||
        std::abs(smoothPreampGain_ - 1.0) >= 1.0e-6 ||
        preampStepping;
    if (!hasEngagedFilters_ && !preampActive) return false;

    const auto channels = static_cast<std::size_t>(channelCount);
    const auto frames = static_cast<std::size_t>(frameCount);
    for (std::size_t frame = 0; frame < frames; ++frame) {
        float* sample = samples + frame * channels;
        double out0 = processSample(static_cast<double>(sample[0]), 0U);
        double out1 = (channels == 2U) ? processSample(static_cast<double>(sample[1]), 1U) : out0;
        advanceFrameState();
        limitFrame(out0, out1, channels);
        sample[0] = std::isfinite(out0)
            ? std::clamp(static_cast<float>(out0), -1.0F, 1.0F)
            : 0.0F;
        if (channels == 2U) {
            sample[1] = std::isfinite(out1)
                ? std::clamp(static_cast<float>(out1), -1.0F, 1.0F)
                : 0.0F;
        }
    }
    settleStates(channels);
    return true;
}

bool ParametricEq::processPcm(std::uint8_t* data, std::size_t byteCount, std::int32_t encoding) noexcept {
    if (data == nullptr || byteCount == 0U) return false;
    syncConfiguration();
    const bool preampStepping = std::abs(smoothPreampGain_ - preampGain_) >= 1.0e-9;
    const bool preampActive = std::abs(preampGain_ - 1.0) >= 1.0e-6 ||
        std::abs(smoothPreampGain_ - 1.0) >= 1.0e-6 ||
        preampStepping;
    if (!hasEngagedFilters_ && !preampActive) return false;

    const auto channels = static_cast<std::size_t>(
        std::clamp<std::int32_t>(channels_, 1, static_cast<std::int32_t>(kMaxChannels)));
    std::size_t bytesPerSample = 0;
    switch (encoding) {
        case kPcm16: bytesPerSample = 2; break;
        case kPcm24Packed: bytesPerSample = 3; break;
        case kPcm32: bytesPerSample = 4; break;
        case kPcmFloat: bytesPerSample = 4; break;
        default: return false;
    }
    const std::size_t frameBytes = bytesPerSample * channels;
    if (frameBytes == 0U) return false;
    const std::size_t frames = byteCount / frameBytes;
    if (frames == 0U) return false;

    const auto readSampleNorm = [encoding](const std::uint8_t* p) noexcept -> double {
        switch (encoding) {
            case kPcm16: {
                std::int16_t raw;
                std::memcpy(&raw, p, sizeof(raw));
                return static_cast<double>(raw) / 32768.0;
            }
            case kPcm24Packed: {
                return static_cast<double>(readInt24(p)) / 8388608.0;
            }
            case kPcm32: {
                std::int32_t raw;
                std::memcpy(&raw, p, sizeof(raw));
                return static_cast<double>(raw) / 2147483648.0;
            }
            case kPcmFloat: {
                float raw;
                std::memcpy(&raw, p, sizeof(raw));
                return std::isfinite(raw) ? static_cast<double>(raw) : 0.0;
            }
            default:
                return 0.0;
        }
    };

    const auto writeSampleNorm = [encoding, this](std::uint8_t* p, double out) noexcept {
        switch (encoding) {
            case kPcm16: {
                const double scaled = std::isfinite(out)
                    ? (out * 32768.0 + tpdfDitherLsb(ditherState_))
                    : 0.0;
                const auto value = static_cast<std::int16_t>(
                    std::llround(std::clamp(scaled, -32768.0, 32767.0)));
                std::memcpy(p, &value, sizeof(value));
                break;
            }
            case kPcm24Packed: {
                const double scaled = std::isfinite(out)
                    ? (out * 8388608.0 + tpdfDitherLsb(ditherState_))
                    : 0.0;
                writeInt24(
                    p,
                    static_cast<std::int32_t>(
                        std::llround(std::clamp(scaled, -8388608.0, 8388607.0))));
                break;
            }
            case kPcm32: {
                const double scaled = std::isfinite(out) ? (out * 2147483648.0) : 0.0;
                const auto value = static_cast<std::int32_t>(
                    std::llround(std::clamp(scaled, -2147483648.0, 2147483647.0)));
                std::memcpy(p, &value, sizeof(value));
                break;
            }
            case kPcmFloat: {
                const float outF = std::isfinite(out)
                    ? std::clamp(static_cast<float>(out), -1.0F, 1.0F)
                    : 0.0F;
                std::memcpy(p, &outF, sizeof(outF));
                break;
            }
            default:
                break;
        }
    };

    for (std::size_t frame = 0; frame < frames; ++frame) {
        std::uint8_t* base = data + frame * frameBytes;
        const double in0 = readSampleNorm(base);
        double out0 = processSample(in0, 0U);
        double out1 = out0;
        if (channels == 2U) {
            const double in1 = readSampleNorm(base + bytesPerSample);
            out1 = processSample(in1, 1U);
        }
        advanceFrameState();
        limitFrame(out0, out1, channels);
        writeSampleNorm(base, out0);
        if (channels == 2U) {
            writeSampleNorm(base + bytesPerSample, out1);
        }
    }
    settleStates(channels);
    return true;
}

ParametricEq::Coefficients ParametricEq::design(const Spec& spec, double sampleRate) noexcept {
    Coefficients c;
    const double frequency = clampCenterFrequency(sampleRate, spec.frequency);
    const double omega = 2.0 * kPi * frequency / sampleRate;
    const double cosine = std::cos(omega);
    const double sine = std::sin(omega);
    // True constant-Q RBJ Audio EQ Cookbook design (matches PeqModel.kt & AutoEQ).
    const double q = std::max(spec.q, 0.05);
    const double alpha = sine / (2.0 * q);
    const double amplitude = std::pow(10.0, spec.gainDb / 40.0);
    double b0 = 1.0, b1 = 0.0, b2 = 0.0, a0 = 1.0, a1 = 0.0, a2 = 0.0;
    switch (spec.type) {
        case kLowShelf: {
            const double twoSqrtAAlpha = 2.0 * std::sqrt(amplitude) * alpha;
            b0 = amplitude * ((amplitude + 1.0) - (amplitude - 1.0) * cosine + twoSqrtAAlpha);
            b1 = 2.0 * amplitude * ((amplitude - 1.0) - (amplitude + 1.0) * cosine);
            b2 = amplitude * ((amplitude + 1.0) - (amplitude - 1.0) * cosine - twoSqrtAAlpha);
            a0 = (amplitude + 1.0) + (amplitude - 1.0) * cosine + twoSqrtAAlpha;
            a1 = -2.0 * ((amplitude - 1.0) + (amplitude + 1.0) * cosine);
            a2 = (amplitude + 1.0) + (amplitude - 1.0) * cosine - twoSqrtAAlpha;
            break;
        }
        case kHighShelf: {
            const double twoSqrtAAlpha = 2.0 * std::sqrt(amplitude) * alpha;
            b0 = amplitude * ((amplitude + 1.0) + (amplitude - 1.0) * cosine + twoSqrtAAlpha);
            b1 = -2.0 * amplitude * ((amplitude - 1.0) + (amplitude + 1.0) * cosine);
            b2 = amplitude * ((amplitude + 1.0) + (amplitude - 1.0) * cosine - twoSqrtAAlpha);
            a0 = (amplitude + 1.0) - (amplitude - 1.0) * cosine + twoSqrtAAlpha;
            a1 = 2.0 * ((amplitude - 1.0) - (amplitude + 1.0) * cosine);
            a2 = (amplitude + 1.0) - (amplitude - 1.0) * cosine - twoSqrtAAlpha;
            break;
        }
        case kLowPass: {
            b0 = (1.0 - cosine) * 0.5;
            b1 = 1.0 - cosine;
            b2 = (1.0 - cosine) * 0.5;
            a0 = 1.0 + alpha;
            a1 = -2.0 * cosine;
            a2 = 1.0 - alpha;
            break;
        }
        case kHighPass: {
            b0 = (1.0 + cosine) * 0.5;
            b1 = -(1.0 + cosine);
            b2 = (1.0 + cosine) * 0.5;
            a0 = 1.0 + alpha;
            a1 = -2.0 * cosine;
            a2 = 1.0 - alpha;
            break;
        }
        case kPeaking:
        default: {
            b0 = 1.0 + alpha * amplitude;
            b1 = -2.0 * cosine;
            b2 = 1.0 - alpha * amplitude;
            a0 = 1.0 + alpha / amplitude;
            a1 = -2.0 * cosine;
            a2 = 1.0 - alpha / amplitude;
            break;
        }
    }
    c.b0 = b0 / a0;
    c.b1 = b1 / a0;
    c.b2 = b2 / a0;
    c.a1 = a1 / a0;
    c.a2 = a2 / a0;
    return c;
}

double ParametricEq::magnitude(const Coefficients& c, double sampleRate, double frequency) noexcept {
    const double omega = 2.0 * kPi * clampProbeFrequency(sampleRate, frequency) / sampleRate;
    const double cos1 = std::cos(omega), sin1 = std::sin(omega);
    const double cos2 = std::cos(2.0 * omega), sin2 = std::sin(2.0 * omega);
    const double nr = c.b0 + c.b1 * cos1 + c.b2 * cos2;
    const double ni = -c.b1 * sin1 - c.b2 * sin2;
    const double dr = 1.0 + c.a1 * cos1 + c.a2 * cos2;
    const double di = -c.a1 * sin1 - c.a2 * sin2;
    return std::sqrt((nr * nr + ni * ni) / std::max(dr * dr + di * di, 1.0e-24));
}

double ParametricEq::responseDb(double sampleRate, double frequency) noexcept {
    const double safeRate = std::max(sampleRate, 8000.0);
    ConfigSnapshot snap;
    readSnapshot(snap);
    if (!snap.enabled) return 0.0;
    double gain = std::pow(10.0, static_cast<double>(snap.preampDb) / 20.0);
    for (std::size_t i = 0; i < snap.count; ++i) {
        if (!snap.filterOn[i]) continue;
        Spec spec;
        spec.type = snap.types[i];
        spec.frequency = static_cast<double>(snap.frequencies[i]);
        spec.gainDb = static_cast<double>(snap.gains[i]);
        spec.q = static_cast<double>(snap.qs[i]);
        const bool passFilter = spec.type == kLowPass || spec.type == kHighPass;
        if (!passFilter && std::abs(spec.gainDb) < 0.001) continue;
        if (spec.frequency >= safeRate * 0.49) continue;
        gain *= magnitude(design(spec, safeRate), safeRate, frequency);
    }
    return 20.0 * std::log10(std::max(gain, 1.0e-12));
}

}  // namespace lastwave::audio
