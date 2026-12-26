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

#include "DspProcessor.h"
#include "SoftLimiter.h"

#include <algorithm>
#include <cmath>
#include <mutex>
#include <vector>

namespace lastwave::audio {
namespace {

constexpr double kPi = 3.1415926535897932384626433832795;
constexpr std::array<double, DspProcessor::kEqualizerBandCount> kEqFrequenciesHz{
    25.0, 40.0, 63.0, 100.0, 160.0,
    250.0, 400.0, 630.0, 1000.0, 1600.0,
    2500.0, 4000.0, 6300.0, 10000.0, 16000.0,
};
// Updating 15 biquads every 32 samples was needlessly expensive while a
// preset was smoothing. 128 samples is still below perceptual control
// latency, while headroom analysis can run much less frequently because the
// lookahead limiter covers the short transition between analyses.
constexpr std::int32_t kEqCoefficientIntervalFrames = 128;
constexpr std::int32_t kEqHeadroomIntervalFrames = 1024;
// Optimal Q = sqrt(2) eliminates resonant ripple between 2/3-octave ISO bands for studio-grade smoothness.
constexpr double kEqQ = 1.4142135623730951;
// Musicolet/Poweramp-style proportional Q: a band tightens as its gain
// magnitude grows, so a big boost stays punchy instead of smearing half the
// spectrum. Neutral at 0 dB and capped so extreme settings stay musical.
inline double eqBandQFor(double gainDb) noexcept {
    return std::min(kEqQ * (1.0 + std::abs(gainDb) / 8.0), 6.0);
}
constexpr float kEqualizerPreLimiterBoostDb = 1.5F;
constexpr float kClarityMakeupGain = 1.04F;
constexpr float kClarityStereoWidth = 1.22F;
// Single source of truth for Studio Master Clarity acoustic specs (shared by
// configure(), applyClarityTrim(), and mirrored in DspMath.kt).
constexpr double kClaritySubBassFreqHz = 24.0;
constexpr double kClaritySubBassQ = 0.7071067811865476;
constexpr double kClarityBassFreqHz = 72.0;
constexpr double kClarityBassQ = 0.80;
constexpr double kClarityBassGainDb = 3.2;
constexpr double kClarityLowMidFreqHz = 280.0;
constexpr double kClarityLowMidQ = 0.90;
constexpr double kClarityLowMidGainDb = -3.0;
constexpr double kClarityBoxinessFreqHz = 750.0;
constexpr double kClarityBoxinessQ = 0.85;
constexpr double kClarityBoxinessGainDb = -1.4;
constexpr double kClarityPresenceFreqHz = 3400.0;
constexpr double kClarityPresenceQ = 0.90;
constexpr double kClarityPresenceGainDb = 3.2;
constexpr double kClarityAirFreqHz = 11000.0;
constexpr double kClarityAirSlope = 0.80;
constexpr double kClarityAirGainDb = 4.0;
constexpr double kClarityMonoBassFreqHz = 130.0;
constexpr double kClarityMonoBassQ = 0.7071067811865476;
constexpr double kClarityExciterFreqHz = 6000.0;
constexpr double kClarityExciterQ = 0.7071067811865476;
constexpr float kClarityTrimMinDb = -12.0F;
constexpr float kClarityTrimMaxDb = 12.0F;
// Native preset trim vectors in header-documented stage order 0..7.
// Mirrored as data in ClarityPresets.kt; REFERENCE is all zeros.
constexpr std::array<float, DspProcessor::kClarityTrimCount> kClarityPresetReferenceTrims{
    0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F};
// SPEAKER: reduced sub-bass lift for small drivers, slightly gentler air.
constexpr std::array<float, DspProcessor::kClarityTrimCount> kClarityPresetSpeakerTrims{
    0.0F, -1.5F, 0.0F, 0.0F, 0.0F, -0.5F, 0.0F, 0.0F};
// HEADPHONE: close-coupled drivers exaggerate bass and presence.
constexpr std::array<float, DspProcessor::kClarityTrimCount> kClarityPresetHeadphoneTrims{
    0.0F, -0.5F, 0.0F, 0.0F, -1.0F, 0.0F, 0.0F, 0.0F};
// DAC: revealing downstream chain, gentler top octave.
constexpr std::array<float, DspProcessor::kClarityTrimCount> kClarityPresetDacTrims{
    0.0F, 0.0F, 0.0F, 0.0F, 0.0F, -1.5F, 0.0F, -1.0F};

double safeFrequency(double sampleRate, double frequency) noexcept {
    return std::clamp(frequency, 1.0, sampleRate * 0.45);
}

float sanitizedClarityTrim(float trimDb) noexcept {
    if (!std::isfinite(trimDb)) return 0.0F;
    return std::clamp(trimDb, kClarityTrimMinDb, kClarityTrimMaxDb);
}

float sanitizedPreampDb(float preampDb) noexcept {
    if (!std::isfinite(preampDb)) return 0.0F;
    return std::clamp(
        preampDb,
        DspProcessor::kEqualizerPreampMinDb,
        DspProcessor::kEqualizerPreampMaxDb);
}

float clarityTrimLinearGain(float trimDb) noexcept {
    // Exact unity for the neutral default, so untouched stages stay
    // bit-identical without needing a bypass branch in the audio loop.
    if (trimDb == 0.0F) return 1.0F;
    return std::pow(10.0F, trimDb / 20.0F);
}

// Live-instance registry backing the JNI broadcast helpers. Control thread
// only (construction, destruction, JNI setters); the audio thread never
// touches it.
std::mutex& clarityRegistryMutex() {
    static std::mutex mutex;
    return mutex;
}

std::vector<DspProcessor*>& clarityRegistry() {
    static std::vector<DspProcessor*> instances;
    return instances;
}

}  // namespace

DspProcessor::DspProcessor() noexcept {
    for (auto& gain : targetEqGainsDb_) gain.store(0.0F, std::memory_order_relaxed);
    for (auto& trim : targetClarityTrimsDb_) trim.store(0.0F, std::memory_order_relaxed);
    std::lock_guard<std::mutex> registryLock(clarityRegistryMutex());
    clarityRegistry().push_back(this);
}

DspProcessor::~DspProcessor() {
    std::lock_guard<std::mutex> registryLock(clarityRegistryMutex());
    auto& instances = clarityRegistry();
    instances.erase(
        std::remove(instances.begin(), instances.end(), this),
        instances.end());
}

void DspProcessor::configure(double sampleRate) noexcept {
    sampleRate_ = std::max(sampleRate, 8000.0);
    lookaheadFrames_ = std::clamp<std::size_t>(
        static_cast<std::size_t>(std::llround(sampleRate_ * kLimiterLookaheadSeconds)),
        1U,
        kMaxLookaheadFrames);
    // Snap clarity parameterization set before the stream opened. Neutral
    // trims add exactly 0.0 to the design gains below, so the default
    // coefficients are unchanged from the fixed reference curve.
    currentClarityWet_ = std::clamp(
        targetClarityWet_.load(std::memory_order_acquire), 0.0F, 1.0F);
    for (std::size_t stage = 0; stage < kClarityTrimCount; ++stage) {
        const float trim = sanitizedClarityTrim(
            targetClarityTrimsDb_[stage].load(std::memory_order_acquire));
        currentClarityTrimsDb_[stage] = trim;
        appliedClarityTrimsDb_[stage] = trim;
        clarityTrimLinear_[stage] = clarityTrimLinearGain(trim);
    }
    clarityExciterAmount_ = kAirExciterAmount * clarityTrimLinear_[7];
    // Studio Master Clarity Acoustic Contouring (single-source constexpr specs):
    subBassHighPass_ = Biquad::highPass(
        sampleRate_, kClaritySubBassFreqHz, kClaritySubBassQ);
    bassFoundation_ = Biquad::peaking(
        sampleRate_, kClarityBassFreqHz, kClarityBassQ,
        kClarityBassGainDb + static_cast<double>(currentClarityTrimsDb_[1]));
    lowMidSeparation_ = Biquad::peaking(
        sampleRate_, kClarityLowMidFreqHz, kClarityLowMidQ,
        kClarityLowMidGainDb + static_cast<double>(currentClarityTrimsDb_[2]));
    boxinessControl_ = Biquad::peaking(
        sampleRate_, kClarityBoxinessFreqHz, kClarityBoxinessQ,
        kClarityBoxinessGainDb + static_cast<double>(currentClarityTrimsDb_[3]));
    presenceDetail_ = Biquad::peaking(
        sampleRate_, kClarityPresenceFreqHz, kClarityPresenceQ,
        kClarityPresenceGainDb + static_cast<double>(currentClarityTrimsDb_[4]));
    airDetail_ = Biquad::highShelf(
        sampleRate_, kClarityAirFreqHz, kClarityAirSlope,
        kClarityAirGainDb + static_cast<double>(currentClarityTrimsDb_[5]));
    // Phase-aligned LR4 Mono-Bass crossover at 130 Hz:
    // Mid passes through LP_LR4 + HP_LR4 (allpass matching HP_LR4 on Side).
    monoBassFilter_ = Biquad::highPass(
        sampleRate_, kClarityMonoBassFreqHz, kClarityMonoBassQ);
    monoBassFold2_ = Biquad::highPass(
        sampleRate_, kClarityMonoBassFreqHz, kClarityMonoBassQ);
    monoBassLow1_ = Biquad::lowPass(
        sampleRate_, kClarityMonoBassFreqHz, kClarityMonoBassQ);
    monoBassLow2_ = Biquad::lowPass(
        sampleRate_, kClarityMonoBassFreqHz, kClarityMonoBassQ);
    airExciterFilter_ = Biquad::highPass(
        sampleRate_, kClarityExciterFreqHz, kClarityExciterQ);
    crossfeed_.configure(sampleRate_, 700.0, 4.5);
    rampPerFrame_ = static_cast<float>(1.0 / (sampleRate_ * 0.050));
    equalizerGainSmoothing_ = static_cast<float>(1.0 - std::exp(
        -static_cast<double>(kEqCoefficientIntervalFrames) / (sampleRate_ * 0.010)));
    preampGainSmoothing_ = static_cast<float>(
        1.0 - std::exp(-1.0 / (sampleRate_ * 0.015)));
    limiterRelease_ = static_cast<float>(
        1.0 - std::exp(-1.0 / (sampleRate_ * 0.150)));
    dcBlockerR_ = static_cast<float>(
        std::exp(-2.0 * kPi * 10.0 / sampleRate_));
    microFadeFrameCount_ = std::max(
        1,
        static_cast<std::int32_t>(std::llround(sampleRate_ * 0.002)));
    currentWet_ = targetEnabled_.load(std::memory_order_acquire) ? 1.0F : 0.0F;
    const bool equalizerEnabled = targetEqualizerEnabled_.load(std::memory_order_acquire);
    activeEqualizerBands_ = 0;
    for (std::size_t band = 0; band < kEqualizerBandCount; ++band) {
        const bool bandFitsOutputRate = kEqFrequenciesHz[band] < sampleRate_ * 0.45;
        currentEqGainsDb_[band] = equalizerEnabled && bandFitsOutputRate
            ? targetEqGainsDb_[band].load(std::memory_order_acquire)
            : 0.0F;
        if (std::abs(currentEqGainsDb_[band]) >= 0.0005F) {
            equalizerBands_[band] = Biquad::peaking(
                sampleRate_, kEqFrequenciesHz[band], eqBandQFor(currentEqGainsDb_[band]), currentEqGainsDb_[band]);
            activeEqualizerBands_ |= static_cast<std::uint16_t>(1U << band);
        } else {
            equalizerBands_[band] = Biquad{};
        }
    }
    equalizerMaximumBoostDb_ = computeEqualizerMaxBoostDb();
    const float headroomDb = activeEqualizerBands_ != 0U
        ? -std::max(0.0F, equalizerMaximumBoostDb_ - kEqualizerPreLimiterBoostDb)
        : 0.0F;
    const float userPreampDb = sanitizedPreampDb(
        targetEqualizerPreampDb_.load(std::memory_order_acquire));
    currentPreampDb_ = headroomDb + userPreampDb;
    targetPreampGain_ = std::pow(10.0F, currentPreampDb_ / 20.0F);
    currentPreampGain_ = targetPreampGain_;
    equalizerUpdateCountdown_ = 0;
    equalizerHeadroomCountdown_ = 0;
    equalizerHeadroomDirty_ = false;
    appliedEqualizerRevision_ = targetEqualizerRevision_.load(std::memory_order_acquire);
    clarityChainActive_ = currentWet_ > 0.0F;
    currentCrossfeedWet_ = (!bitPerfectEnabled_.load(std::memory_order_acquire) &&
        targetCrossfeedEnabled_.load(std::memory_order_acquire) &&
        !crossfeedSpatialBypass_.load(std::memory_order_acquire) &&
        !atmosBypassEnabled_.load(std::memory_order_acquire))
        ? 1.0F
        : 0.0F;
    crossfeedChainActive_ = currentCrossfeedWet_ > 0.0F;
    parametricEq_.configure(sampleRate_, 2);
    reset();
}

void DspProcessor::clearClarityFilters() noexcept {
    subBassHighPass_.clear();
    bassFoundation_.clear();
    lowMidSeparation_.clear();
    boxinessControl_.clear();
    presenceDetail_.clear();
    airDetail_.clear();
    monoBassFilter_.clear();
    monoBassFold2_.clear();
    monoBassLow1_.clear();
    monoBassLow2_.clear();
    airExciterFilter_.clear();
    crossfeed_.clear();
}

void DspProcessor::resetLookaheadLimiter() noexcept {
    limiterGain_ = 1.0F;
    limiterReleaseEnv_ = 1.0F;
    limiterWritePos_ = 0;
    limiterSampleCounter_ = 0;
    limiterDequeHead_ = 0;
    limiterDequeTail_ = 0;
    limiterSumRefreshCounter_ = 0;
    limiterAvgSum_ = static_cast<double>(lookaheadFrames_);
    lookaheadActive_ = false;
    tpPrev1_.fill(0.0F);
    tpPrev2_.fill(0.0F);
    tpPrev3_.fill(0.0F);
    limiterDelayL_.fill(0.0F);
    limiterDelayR_.fill(0.0F);
    limiterAvgBuf_.fill(1.0F);
}

void DspProcessor::reset() noexcept {
    clearClarityFilters();
    for (auto& band : equalizerBands_) band.clear();
    parametricEq_.reset();
    resetLookaheadLimiter();
    microFadePosition_ = 0;
    dcXPrev_.fill(0.0);
    dcYPrev_.fill(0.0);
}

void DspProcessor::setStudioMasterClarity(bool enabled) noexcept {
    targetEnabled_.store(enabled, std::memory_order_release);
}

void DspProcessor::setBitPerfect(bool enabled) noexcept {
    bitPerfectEnabled_.store(enabled, std::memory_order_release);
}

void DspProcessor::setPeakProtectionEnabled(bool enabled) noexcept {
    peakProtectionEnabled_.store(enabled, std::memory_order_release);
}

void DspProcessor::setEqualizer(
    bool enabled,
    const float* gainsDb,
    std::size_t gainCount) noexcept {
    if (gainsDb != nullptr && gainCount == kEqualizerBandCount) {
        for (std::size_t band = 0; band < kEqualizerBandCount; ++band) {
            const float safeGain = std::isfinite(gainsDb[band]) ? gainsDb[band] : 0.0F;
            targetEqGainsDb_[band].store(
                std::clamp(safeGain, -8.0F, 8.0F),
                std::memory_order_release);
        }
    }
    targetEqualizerEnabled_.store(enabled, std::memory_order_release);
    targetEqualizerRevision_.fetch_add(1, std::memory_order_release);
}

void DspProcessor::setEqualizerPreampDb(float preampDb) noexcept {
    targetEqualizerPreampDb_.store(
        sanitizedPreampDb(preampDb),
        std::memory_order_release);
    targetEqualizerRevision_.fetch_add(1, std::memory_order_release);
}

void DspProcessor::setClarityWet(float wet) noexcept {
    if (!std::isfinite(wet)) wet = 1.0F;
    targetClarityWet_.store(std::clamp(wet, 0.0F, 1.0F), std::memory_order_release);
}

void DspProcessor::setClarityTrims(const float* trimsDb, std::size_t trimCount) noexcept {
    if (trimsDb != nullptr && trimCount == kClarityTrimCount) {
        for (std::size_t stage = 0; stage < kClarityTrimCount; ++stage) {
            targetClarityTrimsDb_[stage].store(
                sanitizedClarityTrim(trimsDb[stage]),
                std::memory_order_release);
        }
    }
}

void DspProcessor::setClarityPreset(int preset) noexcept {
    const float* trims = nullptr;
    switch (preset) {
        case kClarityPresetReference:
            trims = kClarityPresetReferenceTrims.data();
            break;
        case kClarityPresetSpeaker:
            trims = kClarityPresetSpeakerTrims.data();
            break;
        case kClarityPresetHeadphone:
            trims = kClarityPresetHeadphoneTrims.data();
            break;
        case kClarityPresetDac:
            trims = kClarityPresetDacTrims.data();
            break;
        default:
            return;
    }
    setClarityTrims(trims, kClarityTrimCount);
}

void DspProcessor::setClarityAtmosBypass(bool bypass) noexcept {
    atmosBypassEnabled_.store(bypass, std::memory_order_release);
}

void DspProcessor::setCrossfeedEnabled(bool enabled) noexcept {
    targetCrossfeedEnabled_.store(enabled, std::memory_order_release);
}

void DspProcessor::setCrossfeedSpatialBypass(bool bypass) noexcept {
    crossfeedSpatialBypass_.store(bypass, std::memory_order_release);
}

void DspProcessor::broadcastClarityWet(float wet) {
    std::lock_guard<std::mutex> registryLock(clarityRegistryMutex());
    for (auto* instance : clarityRegistry()) {
        if (instance != nullptr) instance->setClarityWet(wet);
    }
}

void DspProcessor::broadcastClarityTrims(const float* trimsDb, std::size_t trimCount) {
    std::lock_guard<std::mutex> registryLock(clarityRegistryMutex());
    for (auto* instance : clarityRegistry()) {
        if (instance != nullptr) instance->setClarityTrims(trimsDb, trimCount);
    }
}

void DspProcessor::broadcastClarityPreset(int preset) {
    std::lock_guard<std::mutex> registryLock(clarityRegistryMutex());
    for (auto* instance : clarityRegistry()) {
        if (instance != nullptr) instance->setClarityPreset(preset);
    }
}

void DspProcessor::broadcastClarityAtmosBypass(bool bypass) {
    std::lock_guard<std::mutex> registryLock(clarityRegistryMutex());
    for (auto* instance : clarityRegistry()) {
        if (instance != nullptr) instance->setClarityAtmosBypass(bypass);
    }
}

void DspProcessor::applyClarityTrim(std::size_t stage, float trimDb) noexcept {
    const double trim = static_cast<double>(trimDb);
    switch (stage) {
        case 1:
            bassFoundation_.setPeaking(
                sampleRate_, kClarityBassFreqHz, kClarityBassQ,
                kClarityBassGainDb + trim);
            break;
        case 2:
            lowMidSeparation_.setPeaking(
                sampleRate_, kClarityLowMidFreqHz, kClarityLowMidQ,
                kClarityLowMidGainDb + trim);
            break;
        case 3:
            boxinessControl_.setPeaking(
                sampleRate_, kClarityBoxinessFreqHz, kClarityBoxinessQ,
                kClarityBoxinessGainDb + trim);
            break;
        case 4:
            presenceDetail_.setPeaking(
                sampleRate_, kClarityPresenceFreqHz, kClarityPresenceQ,
                kClarityPresenceGainDb + trim);
            break;
        case 5:
            airDetail_.setHighShelf(
                sampleRate_, kClarityAirFreqHz, kClarityAirSlope,
                kClarityAirGainDb + trim);
            break;
        case 0:
        case 6:
        case 7:
            clarityTrimLinear_[stage] = clarityTrimLinearGain(trimDb);
            clarityExciterAmount_ = kAirExciterAmount * clarityTrimLinear_[7];
            break;
        default:
            break;
    }
}

float DspProcessor::computeEqualizerMaxBoostDb() const noexcept {
    if (activeEqualizerBands_ == 0U) return 0.0F;
    double maxMagDb = 0.0;
    const double minFreq = 20.0;
    const double maxFreq = std::max(minFreq * 1.1, std::min(22000.0, sampleRate_ * 0.48));
    constexpr std::size_t kGridPoints = 241;
    const double ratio = maxFreq / minFreq;
    for (std::size_t point = 0; point < kGridPoints; ++point) {
        const double frequency = minFreq * std::pow(
            ratio,
            static_cast<double>(point) / static_cast<double>(kGridPoints - 1U));
        double magnitude = 1.0;
        for (std::size_t band = 0; band < kEqualizerBandCount; ++band) {
            if ((activeEqualizerBands_ & static_cast<std::uint16_t>(1U << band)) != 0U) {
                magnitude *= equalizerBands_[band].magnitude(sampleRate_, frequency);
            }
        }
        const double db = 20.0 * std::log10(std::max(magnitude, 1.0e-12));
        if (db > maxMagDb) maxMagDb = db;
    }
    for (std::size_t band = 0; band < kEqualizerBandCount; ++band) {
        if ((activeEqualizerBands_ & static_cast<std::uint16_t>(1U << band)) == 0U) continue;
        const double frequency = kEqFrequenciesHz[band];
        if (frequency >= sampleRate_ * 0.49) continue;
        double magnitude = 1.0;
        for (std::size_t b = 0; b < kEqualizerBandCount; ++b) {
            if ((activeEqualizerBands_ & static_cast<std::uint16_t>(1U << b)) != 0U) {
                magnitude *= equalizerBands_[b].magnitude(sampleRate_, frequency);
            }
        }
        const double db = 20.0 * std::log10(std::max(magnitude, 1.0e-12));
        if (db > maxMagDb) maxMagDb = db;
    }
    return static_cast<float>(maxMagDb);
}

void DspProcessor::processLookaheadLimiter(
    float& left,
    float& right,
    bool protectionRequired) noexcept {
    const float inL = std::isfinite(left) ? left : 0.0F;
    const float inR = std::isfinite(right) ? right : 0.0F;

    if (!protectionRequired && !lookaheadActive_) {
        left = std::clamp(inL, -1.0F, 1.0F);
        right = std::clamp(inR, -1.0F, 1.0F);
        return;
    }

    lookaheadActive_ = true;
    const float delayedL = limiterDelayL_[limiterWritePos_];
    const float delayedR = limiterDelayR_[limiterWritePos_];
    limiterDelayL_[limiterWritePos_] = inL;
    limiterDelayR_[limiterWritePos_] = inR;

    // 4-tap Catmull-Rom inter-sample true-peak estimate across recent history.
    const float tpL = std::abs(
        0.5625F * (tpPrev1_[0] + tpPrev2_[0]) - 0.0625F * (inL + tpPrev3_[0]));
    const float tpR = std::abs(
        0.5625F * (tpPrev1_[1] + tpPrev2_[1]) - 0.0625F * (inR + tpPrev3_[1]));
    tpPrev3_[0] = tpPrev2_[0];
    tpPrev2_[0] = tpPrev1_[0];
    tpPrev1_[0] = inL;
    tpPrev3_[1] = tpPrev2_[1];
    tpPrev2_[1] = tpPrev1_[1];
    tpPrev1_[1] = inR;

    const float samplePeak = std::max(std::abs(inL), std::abs(inR));
    const float truePeak = std::max(samplePeak, std::max(tpL, tpR));
    const float instantReq = (protectionRequired && truePeak > kDspOutputCeiling)
        ? (kDspOutputCeiling / truePeak)
        : 1.0F;

    constexpr std::size_t kDequeCap = kMaxLookaheadFrames + 2U;
    const std::uint64_t idx = limiterSampleCounter_++;
    while (limiterDequeHead_ != limiterDequeTail_) {
        const std::size_t back = (limiterDequeTail_ + kDequeCap - 1U) % kDequeCap;
        if (limiterDeque_[back].gain < instantReq) break;
        limiterDequeTail_ = back;
    }
    limiterDeque_[limiterDequeTail_] = PeakEntry{idx, instantReq};
    limiterDequeTail_ = (limiterDequeTail_ + 1U) % kDequeCap;
    while (limiterDequeHead_ != limiterDequeTail_ &&
           limiterDeque_[limiterDequeHead_].index + lookaheadFrames_ < idx) {
        limiterDequeHead_ = (limiterDequeHead_ + 1U) % kDequeCap;
    }
    const float minLookaheadGain = limiterDeque_[limiterDequeHead_].gain;

    if (minLookaheadGain < limiterReleaseEnv_) {
        limiterReleaseEnv_ = minLookaheadGain;
    } else {
        limiterReleaseEnv_ += (minLookaheadGain - limiterReleaseEnv_) * limiterRelease_;
        if (minLookaheadGain - limiterReleaseEnv_ < 1.0e-5F) {
            limiterReleaseEnv_ = minLookaheadGain;
        }
    }

    const float oldVal = limiterAvgBuf_[limiterWritePos_];
    limiterAvgBuf_[limiterWritePos_] = limiterReleaseEnv_;
    limiterAvgSum_ += static_cast<double>(limiterReleaseEnv_) - static_cast<double>(oldVal);
    if (++limiterSumRefreshCounter_ >= 4096U) {
        limiterSumRefreshCounter_ = 0;
        double sum = 0.0;
        for (std::size_t i = 0; i < lookaheadFrames_; ++i) {
            sum += static_cast<double>(limiterAvgBuf_[i]);
        }
        limiterAvgSum_ = sum;
    }
    limiterGain_ = std::clamp(
        static_cast<float>(limiterAvgSum_ / static_cast<double>(lookaheadFrames_)),
        0.0F,
        1.0F);
    limiterWritePos_ = (limiterWritePos_ + 1U) % lookaheadFrames_;

    const float scaledL = delayedL * limiterGain_;
    const float scaledR = delayedR * limiterGain_;
    if (protectionRequired) {
        const float postPeak = std::max(std::abs(scaledL), std::abs(scaledR));
        if (postPeak > kDspSoftKneeThreshold) {
            const float limitedPeak = applySoftLimit(
                postPeak, kDspSoftKneeThreshold, kDspOutputCeiling);
            const float softGain = limitedPeak / postPeak;
            const float maxOut = std::nextafter(kDspOutputCeiling, 0.0F);
            left = std::clamp(scaledL * softGain, -maxOut, maxOut);
            right = std::clamp(scaledR * softGain, -maxOut, maxOut);
        } else {
            left = scaledL;
            right = scaledR;
        }
    } else {
        left = std::clamp(scaledL, -1.0F, 1.0F);
        right = std::clamp(scaledR, -1.0F, 1.0F);
    }
}

void DspProcessor::process(
    float* samples,
    std::int32_t frameCount,
    std::int32_t channelCount) noexcept {
    if (samples == nullptr || frameCount <= 0 || (channelCount != 1 && channelCount != 2)) return;
    const bool parametricApplied = parametricEq_.process(samples, frameCount, channelCount);
    const auto clampParametricOutput = [&]() noexcept {
        if (!parametricApplied) return;
        const std::size_t count = static_cast<std::size_t>(frameCount) *
            static_cast<std::size_t>(channelCount);
        for (std::size_t i = 0; i < count; ++i) {
            const float value = samples[i];
            samples[i] = std::isfinite(value) ? std::clamp(value, -1.0F, 1.0F) : 0.0F;
        }
    };
    if (bitPerfectEnabled_.load(std::memory_order_acquire)) {
        clampParametricOutput();
        return;
    }
    // Atmos-aware bypass forces the clarity chain off independent of the
    // on/off toggle, keeping multichannel/spatial content untouched while
    // preserving the toggle state for stereo afterwards.
    const bool atmosBypassed = atmosBypassEnabled_.load(std::memory_order_acquire);
    const float target = (targetEnabled_.load(std::memory_order_acquire) && !atmosBypassed)
        ? 1.0F
        : 0.0F;
    const bool crossfeedWanted = targetCrossfeedEnabled_.load(std::memory_order_acquire) &&
        !crossfeedSpatialBypass_.load(std::memory_order_acquire) &&
        !atmosBypassed &&
        channelCount == 2;
    const float targetCrossfeedWet = crossfeedWanted ? 1.0F : 0.0F;
    const bool peakProtectionEnabled = peakProtectionEnabled_.load(std::memory_order_acquire);
    const auto equalizerRevision = targetEqualizerRevision_.load(std::memory_order_acquire);
    if (equalizerRevision != appliedEqualizerRevision_) {
        appliedEqualizerRevision_ = equalizerRevision;
        equalizerUpdateCountdown_ = 0;
        equalizerHeadroomCountdown_ = 0;
    }
    if (target > 0.0F) clarityChainActive_ = true;
    if (targetCrossfeedWet > 0.0F) crossfeedChainActive_ = true;

    bool targetEqualizerHasGain = false;
    if (targetEqualizerEnabled_.load(std::memory_order_acquire)) {
        for (std::size_t band = 0; band < kEqualizerBandCount; ++band) {
            if (kEqFrequenciesHz[band] < sampleRate_ * 0.45 &&
                std::abs(targetEqGainsDb_[band].load(std::memory_order_acquire)) >= 0.0005F) {
                targetEqualizerHasGain = true;
                break;
            }
        }
    }
    const float userPreampDb = sanitizedPreampDb(
        targetEqualizerPreampDb_.load(std::memory_order_acquire));
    const bool enhancementTargeted = target > 0.0F ||
        targetCrossfeedWet > 0.0F ||
        targetEqualizerHasGain ||
        std::abs(userPreampDb) >= 0.0005F;
    const bool enhancementStateActive = currentWet_ > 0.0F ||
        currentCrossfeedWet_ > 0.0F ||
        activeEqualizerBands_ != 0U ||
        std::abs(currentPreampGain_ - 1.0F) >= 0.00001F ||
        std::abs(targetPreampGain_ - 1.0F) >= 0.00001F ||
        std::abs(limiterGain_ - 1.0F) >= 0.00001F ||
        std::abs(limiterReleaseEnv_ - 1.0F) >= 0.00001F ||
        lookaheadActive_;
    // Peak protection is needed while an enhancement is active or releasing,
    // not on untouched program material.
    const bool protectionRequired = peakProtectionEnabled &&
        (enhancementTargeted || enhancementStateActive);
    const bool controlsBypassed = !enhancementTargeted && !protectionRequired;
    const bool stateBypassed = currentWet_ == 0.0F &&
        currentCrossfeedWet_ == 0.0F &&
        activeEqualizerBands_ == 0U &&
        std::abs(currentPreampGain_ - 1.0F) < 0.00001F &&
        std::abs(targetPreampGain_ - 1.0F) < 0.00001F &&
        std::abs(limiterGain_ - 1.0F) < 0.00001F &&
        std::abs(limiterReleaseEnv_ - 1.0F) < 0.00001F &&
        !lookaheadActive_;
    if (controlsBypassed && stateBypassed) {
        clampParametricOutput();
        return;
    }

    for (std::int32_t frame = 0; frame < frameCount; ++frame) {
        if (currentWet_ < target) {
            currentWet_ = std::min(target, currentWet_ + rampPerFrame_);
        } else if (currentWet_ > target) {
            currentWet_ = std::max(target, currentWet_ - rampPerFrame_);
        }
        // Clarity wet/dry mix follows the same 50 ms ramp so mix and preset
        // moves never click. At the default 1.0 the factor stays exactly
        // 1.0, keeping the output bit-identical.
        const float targetClarityMix = std::clamp(
            targetClarityWet_.load(std::memory_order_acquire), 0.0F, 1.0F);
        if (currentClarityWet_ < targetClarityMix) {
            currentClarityWet_ = std::min(targetClarityMix, currentClarityWet_ + rampPerFrame_);
        } else if (currentClarityWet_ > targetClarityMix) {
            currentClarityWet_ = std::max(targetClarityMix, currentClarityWet_ - rampPerFrame_);
        }

        if (equalizerUpdateCountdown_-- <= 0) {
            const bool eqEnabled = targetEqualizerEnabled_.load(std::memory_order_acquire);
            bool coefficientsChanged = false;
            std::uint16_t nextActiveBands = 0;
            if (eqEnabled || activeEqualizerBands_ != 0U) {
                for (std::size_t band = 0; band < kEqualizerBandCount; ++band) {
                    const bool bandFitsOutputRate = kEqFrequenciesHz[band] < sampleRate_ * 0.45;
                    const float targetGain = eqEnabled && bandFitsOutputRate
                        ? targetEqGainsDb_[band].load(std::memory_order_acquire)
                        : 0.0F;
                    const float previousGain = currentEqGainsDb_[band];
                    currentEqGainsDb_[band] +=
                        (targetGain - currentEqGainsDb_[band]) * equalizerGainSmoothing_;
                    if (std::abs(targetGain - currentEqGainsDb_[band]) < 0.0005F) {
                        currentEqGainsDb_[band] = targetGain;
                    }
                    const bool bandChanged =
                        std::abs(previousGain - currentEqGainsDb_[band]) > 0.000001F;
                    coefficientsChanged = coefficientsChanged || bandChanged;
                    if (bandChanged) {
                        equalizerBands_[band].setPeaking(
                            sampleRate_, kEqFrequenciesHz[band], eqBandQFor(currentEqGainsDb_[band]), currentEqGainsDb_[band]);
                    }
                    if (std::abs(currentEqGainsDb_[band]) >= 0.0005F ||
                        std::abs(targetGain) >= 0.0005F) {
                        nextActiveBands |= static_cast<std::uint16_t>(1U << band);
                    }
                }
            }
            const auto deactivatedBands = static_cast<std::uint16_t>(
                activeEqualizerBands_ & static_cast<std::uint16_t>(~nextActiveBands));
            for (std::size_t band = 0; band < kEqualizerBandCount; ++band) {
                if ((deactivatedBands & static_cast<std::uint16_t>(1U << band)) != 0U) {
                    equalizerBands_[band].clear();
                }
            }
            activeEqualizerBands_ = nextActiveBands;
            if (activeEqualizerBands_ == 0U) {
                equalizerMaximumBoostDb_ = 0.0F;
                equalizerHeadroomCountdown_ = 0;
                equalizerHeadroomDirty_ = false;
            } else {
                if (coefficientsChanged) {
                    equalizerHeadroomDirty_ = true;
                }
                if (equalizerHeadroomCountdown_ > 0) {
                    equalizerHeadroomCountdown_ = std::max(
                        0, equalizerHeadroomCountdown_ - kEqCoefficientIntervalFrames);
                }
                if (equalizerHeadroomDirty_ && equalizerHeadroomCountdown_ <= 0) {
                    equalizerMaximumBoostDb_ = computeEqualizerMaxBoostDb();
                    equalizerHeadroomCountdown_ = kEqHeadroomIntervalFrames;
                    equalizerHeadroomDirty_ = false;
                }
            }
            const float headroomDb = activeEqualizerBands_ != 0U
                ? -std::max(0.0F, equalizerMaximumBoostDb_ - kEqualizerPreLimiterBoostDb)
                : 0.0F;
            const float liveUserPreampDb = sanitizedPreampDb(
                targetEqualizerPreampDb_.load(std::memory_order_acquire));
            const float targetPreampDb = headroomDb + liveUserPreampDb;
            if (targetPreampDb != currentPreampDb_) {
                currentPreampDb_ = targetPreampDb;
                targetPreampGain_ = std::pow(10.0F, currentPreampDb_ / 20.0F);
            }
            // Per-stage clarity trims ease with the same refresh interval
            // and smoothing factor as the equalizer, so trim and preset
            // moves crossfade instead of clicking. Neutral trims never
            // trigger a rebuild, leaving every coefficient untouched.
            for (std::size_t stage = 0; stage < kClarityTrimCount; ++stage) {
                const float trimTarget = sanitizedClarityTrim(
                    targetClarityTrimsDb_[stage].load(std::memory_order_acquire));
                float& trimCurrent = currentClarityTrimsDb_[stage];
                trimCurrent += (trimTarget - trimCurrent) * equalizerGainSmoothing_;
                if (std::abs(trimTarget - trimCurrent) < 0.0005F) {
                    trimCurrent = trimTarget;
                }
                if (trimCurrent != appliedClarityTrimsDb_[stage]) {
                    appliedClarityTrimsDb_[stage] = trimCurrent;
                    applyClarityTrim(stage, trimCurrent);
                }
            }
            equalizerUpdateCountdown_ = kEqCoefficientIntervalFrames - 1;
        }

        const float preampDiff = targetPreampGain_ - currentPreampGain_;
        if (std::abs(preampDiff) < 1.0e-6F) {
            currentPreampGain_ = targetPreampGain_;
        } else {
            currentPreampGain_ += preampDiff * preampGainSmoothing_;
        }

        const std::size_t offset = static_cast<std::size_t>(frame) *
            static_cast<std::size_t>(channelCount);
        // One-pole DC blocker ahead of all gain staging: a stream DC offset
        // asymmetrically consumes peak headroom and clicks at boundaries.
        const float rawLeft = samples[offset];
        const double dcInputLeft = std::isfinite(rawLeft) ? static_cast<double>(rawLeft) : 0.0;
        const double dcOutputLeft =
            dcInputLeft - dcXPrev_[0] + static_cast<double>(dcBlockerR_) * dcYPrev_[0];
        dcXPrev_[0] = dcInputLeft;
        dcYPrev_[0] = dcOutputLeft;
        float equalizedLeft = static_cast<float>(dcOutputLeft) * currentPreampGain_;
        float equalizedRight;
        if (channelCount == 2) {
            const float rawRight = samples[offset + 1U];
            const double dcInputRight = std::isfinite(rawRight) ? static_cast<double>(rawRight) : 0.0;
            const double dcOutputRight =
                dcInputRight - dcXPrev_[1] + static_cast<double>(dcBlockerR_) * dcYPrev_[1];
            dcXPrev_[1] = dcInputRight;
            dcYPrev_[1] = dcOutputRight;
            equalizedRight = static_cast<float>(dcOutputRight) * currentPreampGain_;
        } else {
            equalizedRight = equalizedLeft;
        }
        if (activeEqualizerBands_ != 0U) {
            for (std::size_t band = 0; band < kEqualizerBandCount; ++band) {
                if ((activeEqualizerBands_ & static_cast<std::uint16_t>(1U << band)) == 0U) {
                    continue;
                }
                equalizedLeft = equalizerBands_[band].tick(equalizedLeft, 0);
                if (channelCount == 2) {
                    equalizedRight = equalizerBands_[band].tick(equalizedRight, 1);
                }
            }
            if (channelCount == 1) equalizedRight = equalizedLeft;
        }

        const float dryLeft = equalizedLeft;
        const float dryRight = equalizedRight;

        float outputLeft = dryLeft;
        float outputRight = dryRight;
        if (clarityChainActive_) {
            const float clarityMix = currentWet_ * currentClarityWet_;
            float wetLeft = subBassHighPass_.tick(dryLeft, 0) * clarityTrimLinear_[0];
            float wetRight = channelCount == 2
                ? subBassHighPass_.tick(dryRight, 1) * clarityTrimLinear_[0]
                : wetLeft;
            wetLeft = bassFoundation_.tick(wetLeft, 0);
            wetRight = channelCount == 2
                ? bassFoundation_.tick(wetRight, 1)
                : wetLeft;
            wetLeft = lowMidSeparation_.tick(wetLeft, 0);
            wetRight = channelCount == 2
                ? lowMidSeparation_.tick(wetRight, 1)
                : wetLeft;
            wetLeft = boxinessControl_.tick(wetLeft, 0);
            wetRight = channelCount == 2
                ? boxinessControl_.tick(wetRight, 1)
                : wetLeft;
            wetLeft = presenceDetail_.tick(wetLeft, 0);
            wetRight = channelCount == 2
                ? presenceDetail_.tick(wetRight, 1)
                : wetLeft;
            wetLeft = airDetail_.tick(wetLeft, 0);
            wetRight = channelCount == 2
                ? airDetail_.tick(wetRight, 1)
                : wetLeft;

            // Harmonic Air Exciter: strictly monotonic bounded tanh saturator above 6 kHz.
            const float exciterInLeft = airExciterFilter_.tick(dryLeft, 0);
            const float exciterInRight = channelCount == 2
                ? airExciterFilter_.tick(dryRight, 1)
                : exciterInLeft;
            const float excitedLeft = applyAirExciter(exciterInLeft);
            const float excitedRight = applyAirExciter(exciterInRight);
            wetLeft += excitedLeft * clarityExciterAmount_;
            wetRight += excitedRight * clarityExciterAmount_;

            if (channelCount == 2) {
                const float mid = (wetLeft + wetRight) * 0.5F;
                const float rawSide = (wetLeft - wetRight) * 0.5F;
                // Phase-aligned 4th-order Linkwitz-Riley mono-bass crossover at 130 Hz:
                // LP(mid) + HP(mid) produces an exact LR4 allpass whose phase matches HP(side).
                const float midLow = monoBassLow2_.tick(monoBassLow1_.tick(mid, 0), 0);
                const float midHigh = monoBassFold2_.tick(monoBassFilter_.tick(mid, 1), 1);
                const float midAligned = midLow + midHigh;
                const float sideHigh =
                    monoBassFold2_.tick(monoBassFilter_.tick(rawSide, 0), 0) * clarityTrimLinear_[6];
                const float wideSide = sideHigh * kClarityStereoWidth;
                wetLeft = midAligned + wideSide;
                wetRight = midAligned - wideSide;
            }
            wetLeft *= kClarityMakeupGain;
            wetRight *= kClarityMakeupGain;
            outputLeft += (wetLeft - dryLeft) * clarityMix;
            outputRight += (wetRight - dryRight) * clarityMix;
        }

        if (currentCrossfeedWet_ < targetCrossfeedWet) {
            currentCrossfeedWet_ = std::min(targetCrossfeedWet, currentCrossfeedWet_ + rampPerFrame_);
        } else if (currentCrossfeedWet_ > targetCrossfeedWet) {
            currentCrossfeedWet_ = std::max(targetCrossfeedWet, currentCrossfeedWet_ - rampPerFrame_);
        }
        if (channelCount == 2 && currentCrossfeedWet_ > 0.0F) {
            float cfLeft = outputLeft;
            float cfRight = outputRight;
            crossfeed_.process(cfLeft, cfRight);
            outputLeft += (cfLeft - outputLeft) * currentCrossfeedWet_;
            outputRight += (cfRight - outputRight) * currentCrossfeedWet_;
        }

        if (microFadePosition_ < microFadeFrameCount_) {
            const double phase = kPi * static_cast<double>(microFadePosition_ + 1) /
                static_cast<double>(microFadeFrameCount_);
            const float microGain = static_cast<float>(0.5 * (1.0 - std::cos(phase)));
            outputLeft *= microGain;
            outputRight *= microGain;
            ++microFadePosition_;
        }

        processLookaheadLimiter(outputLeft, outputRight, protectionRequired);
        samples[offset] = outputLeft;
        if (channelCount == 2) samples[offset + 1U] = outputRight;
    }
    for (auto& band : equalizerBands_) band.settle();
    for (Biquad* filter : {&subBassHighPass_, &bassFoundation_, &lowMidSeparation_, &boxinessControl_,
             &presenceDetail_, &airDetail_, &monoBassFilter_, &monoBassFold2_,
             &monoBassLow1_, &monoBassLow2_, &airExciterFilter_}) {
        filter->settle();
    }
    if (crossfeedChainActive_) {
        crossfeed_.settle();
    }
    for (std::size_t ch = 0; ch < 2U; ++ch) {
        dcXPrev_[ch] = flushDenormal(dcXPrev_[ch]);
        dcYPrev_[ch] = flushDenormal(dcYPrev_[ch]);
    }

    if (target == 0.0F && currentWet_ == 0.0F && clarityChainActive_) {
        // Once bypass has fully crossfaded, clear ALL clarity filter states
        // including monoBassFilter_, monoBassFold2_, monoBassLow1/2_, and airExciterFilter_.
        clearClarityFilters();
        clarityChainActive_ = false;
    }
    if (targetCrossfeedWet == 0.0F && currentCrossfeedWet_ == 0.0F && crossfeedChainActive_) {
        crossfeed_.clear();
        crossfeedChainActive_ = false;
    }
}

DspProcessor::Biquad DspProcessor::Biquad::lowPass(
    double sampleRate,
    double frequency,
    double q) noexcept {
    Biquad filter;
    const double omega = 2.0 * kPi * safeFrequency(sampleRate, frequency) / sampleRate;
    const double cosine = std::cos(omega);
    const double alpha = std::sin(omega) / (2.0 * std::max(q, 0.01));
    const double a0 = 1.0 + alpha;
    filter.b0 = ((1.0 - cosine) * 0.5) / a0;
    filter.b1 = (1.0 - cosine) / a0;
    filter.b2 = filter.b0;
    filter.a1 = (-2.0 * cosine) / a0;
    filter.a2 = (1.0 - alpha) / a0;
    return filter;
}

DspProcessor::Biquad DspProcessor::Biquad::highPass(
    double sampleRate,
    double frequency,
    double q) noexcept {
    Biquad filter;
    const double omega = 2.0 * kPi * safeFrequency(sampleRate, frequency) / sampleRate;
    const double cosine = std::cos(omega);
    const double alpha = std::sin(omega) / (2.0 * std::max(q, 0.01));
    const double a0 = 1.0 + alpha;
    filter.b0 = ((1.0 + cosine) * 0.5) / a0;
    filter.b1 = -(1.0 + cosine) / a0;
    filter.b2 = filter.b0;
    filter.a1 = (-2.0 * cosine) / a0;
    filter.a2 = (1.0 - alpha) / a0;
    return filter;
}

DspProcessor::Biquad DspProcessor::Biquad::peaking(
    double sampleRate,
    double frequency,
    double q,
    double gainDb) noexcept {
    Biquad filter;
    const double omega = 2.0 * kPi * safeFrequency(sampleRate, frequency) / sampleRate;
    const double cosine = std::cos(omega);
    const double alpha = std::sin(omega) / (2.0 * std::max(q, 0.01));
    const double amplitude = std::pow(10.0, gainDb / 40.0);
    const double a0 = 1.0 + alpha / amplitude;
    filter.b0 = (1.0 + alpha * amplitude) / a0;
    filter.b1 = (-2.0 * cosine) / a0;
    filter.b2 = (1.0 - alpha * amplitude) / a0;
    filter.a1 = filter.b1;
    filter.a2 = (1.0 - alpha / amplitude) / a0;
    return filter;
}

DspProcessor::Biquad DspProcessor::Biquad::highShelf(
    double sampleRate,
    double frequency,
    double slope,
    double gainDb) noexcept {
    Biquad filter;
    const double omega = 2.0 * kPi * safeFrequency(sampleRate, frequency) / sampleRate;
    const double cosine = std::cos(omega);
    const double sine = std::sin(omega);
    const double amplitude = std::pow(10.0, gainDb / 40.0);
    const double safeSlope = std::clamp(slope, 0.1, 1.0);
    const double alpha = (sine * 0.5) * std::sqrt(
        (amplitude + 1.0 / amplitude) * (1.0 / safeSlope - 1.0) + 2.0);
    const double beta = 2.0 * std::sqrt(amplitude) * alpha;
    const double a0 =
        (amplitude + 1.0) - (amplitude - 1.0) * cosine + beta;
    filter.b0 = amplitude *
        ((amplitude + 1.0) + (amplitude - 1.0) * cosine + beta) / a0;
    filter.b1 = -2.0 * amplitude *
        ((amplitude - 1.0) + (amplitude + 1.0) * cosine) / a0;
    filter.b2 = amplitude *
        ((amplitude + 1.0) + (amplitude - 1.0) * cosine - beta) / a0;
    filter.a1 = 2.0 *
        ((amplitude - 1.0) - (amplitude + 1.0) * cosine) / a0;
    filter.a2 =
        ((amplitude + 1.0) - (amplitude - 1.0) * cosine - beta) / a0;
    return filter;
}

void DspProcessor::Biquad::setPeaking(
    double sampleRate,
    double frequency,
    double q,
    double gainDb) noexcept {
    const Biquad coefficients = peaking(sampleRate, frequency, q, gainDb);
    b0 = coefficients.b0;
    b1 = coefficients.b1;
    b2 = coefficients.b2;
    a1 = coefficients.a1;
    a2 = coefficients.a2;
}

void DspProcessor::Biquad::setHighShelf(
    double sampleRate,
    double frequency,
    double slope,
    double gainDb) noexcept {
    const Biquad coefficients = highShelf(sampleRate, frequency, slope, gainDb);
    b0 = coefficients.b0;
    b1 = coefficients.b1;
    b2 = coefficients.b2;
    a1 = coefficients.a1;
    a2 = coefficients.a2;
}

double DspProcessor::Biquad::magnitude(double sampleRate, double frequency) const noexcept {
    const double omega = 2.0 * kPi * safeFrequency(sampleRate, frequency) / sampleRate;
    const double cosine = std::cos(omega);
    const double sine = std::sin(omega);
    const double cosine2 = std::cos(2.0 * omega);
    const double sine2 = std::sin(2.0 * omega);
    const double numeratorReal = b0 + b1 * cosine + b2 * cosine2;
    const double numeratorImaginary = -b1 * sine - b2 * sine2;
    const double denominatorReal = 1.0 + a1 * cosine + a2 * cosine2;
    const double denominatorImaginary = -a1 * sine - a2 * sine2;
    const double numeratorPower = numeratorReal * numeratorReal +
        numeratorImaginary * numeratorImaginary;
    const double denominatorPower = denominatorReal * denominatorReal +
        denominatorImaginary * denominatorImaginary;
    return std::sqrt(numeratorPower / std::max(denominatorPower, 1.0e-24));
}

void DspProcessor::Crossfeed::configure(
    double sampleRate,
    double cutoffHz,
    double levelDb) noexcept {
    // Reference BS2B topology: complementary single-pole low-pass crossfeed
    // and high-boost direct path. 700 Hz / 4.5 dB is Bauer's default profile.
    const double frequencyLow = safeFrequency(sampleRate, cutoffHz);
    const double feedLevel = std::abs(levelDb);
    const double gainDbLow = feedLevel * (-5.0 / 6.0) - 3.0;
    const double gainDbHigh = feedLevel / 6.0 - 3.0;
    const double gainLow = std::pow(10.0, gainDbLow / 20.0);
    const double gainHigh = 1.0 - std::pow(10.0, gainDbHigh / 20.0);
    const double frequencyHigh = frequencyLow * std::pow(
        2.0,
        (gainDbLow - 20.0 * std::log10(gainHigh)) / 12.0);

    const double xLow = std::exp(-2.0 * kPi * frequencyLow / sampleRate);
    b1Low = xLow;
    a0Low = gainLow * (1.0 - xLow);

    const double xHigh = std::exp(
        -2.0 * kPi * safeFrequency(sampleRate, frequencyHigh) / sampleRate);
    b1High = xHigh;
    a0High = 1.0 - gainHigh * (1.0 - xHigh);
    a1High = -xHigh;
    gain = 1.0 / (1.0 - gainHigh + gainLow);
    clear();
}

}  // namespace lastwave::audio
