package com.lastwave.app.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** Per-song spatialization modes behind the now-playing screen's toggle. */
enum class SpatializationMode(val label: String) {
    OFF("Off"),
    D8("8D"),
    D16("16D"),
}

/** The path the 8D / 16D source travels around the head. */
enum class SpatialPath(val label: String) {
    /** Original behavior: full circle for 8D, ear-to-ear swing for 16D. */
    CLASSIC("Classic"),
    /** A full orbit around the head, for both 8D and 16D. */
    ORBIT("Orbit"),
    /** Lissajous figure-8: ear-to-ear sweep plus front-to-back depth. */
    FIGURE8("Figure 8"),
}

internal const val DENORMAL_FLOOR = 1.0e-20f
internal const val SOFT_LIMIT_THRESHOLD = 0.90f
internal const val SOFT_LIMIT_CEILING = 0.9885531f // -0.1 dBFS, strictly < 1.0

/** Flushes non-finite values and subnormals below [DENORMAL_FLOOR] to zero. */
internal fun flushDenormal(x: Float): Float =
    if (!x.isFinite() || abs(x) < DENORMAL_FLOOR) 0f else x

/** Flushes non-finite doubles and subnormals to zero. */
internal fun flushDenormalDouble(x: Double): Double =
    if (!x.isFinite() || abs(x) < 1.0e-24) 0.0 else x

/**
 * C2-continuous soft limiter matching native `SoftLimiter.h`:
 * - Non-finite inputs return 0.
 * - `|x| <= threshold` passes bit-exact.
 * - `|x| > threshold` bends smoothly via `tanh` and stays strictly `< ceiling`.
 */
internal fun softLimitSample(
    x: Float,
    threshold: Float = SOFT_LIMIT_THRESHOLD,
    ceiling: Float = SOFT_LIMIT_CEILING,
): Float {
    if (!x.isFinite() || !(ceiling > 0f)) return 0f
    val safeCeiling = minOf(ceiling, 1f)
    val maxOut = Math.nextDown(safeCeiling)
    val safeThreshold = threshold.coerceIn(0f, maxOut)
    val a = abs(x)
    if (a <= safeThreshold) return x
    val t = safeThreshold.toDouble()
    val c = safeCeiling.toDouble()
    val knee = c - t
    if (knee <= 0.0) return if (x >= 0f) maxOut else -maxOut
    val y = t + knee * tanh((a.toDouble() - t) / knee)
    val out = minOf(y.toFloat(), maxOut)
    return if (x >= 0f) out else -out
}

/** One-pole low-pass coefficient with sample-rate-invariant cutoff [cutoffHz]. */
internal fun onePoleAlpha(sampleRateHz: Int, cutoffHz: Double): Float {
    if (sampleRateHz <= 0) return 1f
    val fc = cutoffHz.coerceIn(10.0, sampleRateHz * 0.45)
    return (1.0 - exp(-2.0 * PI * fc / sampleRateHz)).toFloat().coerceIn(0.0001f, 0.9999f)
}

/** Sample-rate-invariant smoothing coefficient `1 - exp(-1 / (tauSec * sr))`. */
internal fun timeConstantAlpha(sampleRateHz: Int, tauSec: Double): Float {
    if (sampleRateHz <= 0 || tauSec <= 0.0) return 1f
    return (1.0 - exp(-1.0 / (tauSec * sampleRateHz))).toFloat().coerceIn(0.00001f, 1f)
}

/** Comb-filter damping alpha targeting a warm ~3.5 kHz roll-off at any sample rate. */
internal fun combDampAlpha(sampleRateHz: Int, cutoffHz: Double = 3500.0): Float =
    onePoleAlpha(sampleRateHz, cutoffHz)

/** Smooth front-to-back head-shadow cutoff: 18 kHz front -> 2.2 kHz directly behind. */
internal fun headShadowCutoffHz(behindness: Float): Double {
    val b = behindness.coerceIn(0f, 1f).toDouble()
    return 18_000.0 + (2_200.0 - 18_000.0) * b
}

private const val HEAD_RADIUS_M = 0.0875
private const val SPEED_OF_SOUND_MS = 343.0
internal const val MAX_ITD_SECONDS = 0.0007

/**
 * Woodworth spherical-head interaural time difference (seconds) for any azimuth
 * (`0` = front, `+PI/2` = right, `-PI/2` = left, `+-PI` = behind).
 */
internal fun woodworthItdSeconds(azimuthRad: Double): Double {
    val phi = abs(asin(sin(azimuthRad).coerceIn(-1.0, 1.0)))
    return (HEAD_RADIUS_M / SPEED_OF_SOUND_MS) * (abs(sin(phi)) + phi)
}

/** 4-point Catmull-Rom cubic Hermite interpolation preserving HF content. */
internal fun cubicHermite(ym1: Float, y0: Float, y1: Float, y2: Float, t: Float): Float {
    val c0 = y0
    val c1 = 0.5f * (y1 - ym1)
    val c2 = ym1 - 2.5f * y0 + 2f * y1 - 0.5f * y2
    val c3 = 0.5f * (y2 - ym1) + 1.5f * (y0 - y1)
    return ((c3 * t + c2) * t + c1) * t + c0
}

/** Unified azimuth-derived spatial cues shared by every 8D/16D mode and path. */
internal data class SpatialCue(
    val lateral: Float,
    val behindness: Float,
    val gL: Float,
    val gR: Float,
    val delayLSamples: Float,
    val delayRSamples: Float,
)

/**
 * Maps azimuth (`0` = front, `+PI/2` = right, `-PI/2` = left, `+-PI` = back) to
 * equal-power ILD gains (`gL^2 + gR^2 == 1.0` everywhere) and consistent far-ear
 * Woodworth ITD (right source -> `gR > gL` and left ear delayed).
 */
internal fun computeSpatialCue(
    azimuthRad: Double,
    sampleRateHz: Int,
    maxDelaySamples: Float,
): SpatialCue {
    val lateralD = sin(azimuthRad).coerceIn(-1.0, 1.0)
    val behindnessD = ((1.0 - cos(azimuthRad)) * 0.5).coerceIn(0.0, 1.0)
    val panAngle = (lateralD + 1.0) * 0.25 * PI
    val gL = cos(panAngle).toFloat()
    val gR = sin(panAngle).toFloat()
    val tauSamples = (woodworthItdSeconds(azimuthRad) * sampleRateHz).toFloat().coerceIn(0f, maxDelaySamples)
    val delayL = if (lateralD >= 0.0) tauSamples else 0f
    val delayR = if (lateralD < 0.0) tauSamples else 0f
    return SpatialCue(
        lateral = lateralD.toFloat(),
        behindness = behindnessD.toFloat(),
        gL = gL,
        gR = gR,
        delayLSamples = delayL,
        delayRSamples = delayR,
    )
}

/**
 * True Schroeder/Dattorro allpass diffuser:
 * `H(z) = (z^-D - g) / (1 - g * z^-D)` with exact unit magnitude `|H(e^jw)| == 1`.
 */
internal class AllpassDiffuser(
    delaySamples: Int,
    private val g: Float = 0.5f,
) {
    private val buf = FloatArray(delaySamples.coerceAtLeast(1))
    private var idx = 0

    fun process(input: Float): Float {
        val x = flushDenormal(input)
        val bufOut = buf[idx]
        val v = flushDenormal(x + g * bufOut)
        buf[idx] = v
        idx++
        if (idx >= buf.size) idx = 0
        return flushDenormal(bufOut - g * v)
    }

    fun clear() {
        Arrays.fill(buf, 0f)
        idx = 0
    }
}

/** Parallel damped comb filter with SR-invariant one-pole LP damping. */
internal class DampedComb(
    delaySamples: Int,
    private val feedback: Float = 0.70f,
) {
    private val buf = FloatArray(delaySamples.coerceAtLeast(1))
    private var idx = 0
    private var store = 0f

    fun process(input: Float, dampAlpha: Float): Float {
        val x = flushDenormal(input)
        val y = buf[idx]
        store = flushDenormal(store + dampAlpha * (y - store))
        buf[idx] = flushDenormal(x + store * feedback)
        idx++
        if (idx >= buf.size) idx = 0
        return y
    }

    fun clear() {
        Arrays.fill(buf, 0f)
        idx = 0
        store = 0f
    }
}

/** Stereo-decorrelated Freeverb-style bank: 4 damped combs + 3 series allpasses. */
internal class ReverbChannel(
    combDelays: IntArray,
    allpassDelays: IntArray,
    feedback: Float = 0.70f,
    allpassGain: Float = 0.5f,
) {
    private val combs = Array(combDelays.size) { DampedComb(combDelays[it], feedback) }
    private val allpasses = Array(allpassDelays.size) { AllpassDiffuser(allpassDelays[it], allpassGain) }

    fun process(input: Float, dampAlpha: Float): Float {
        var sum = 0f
        for (i in combs.indices) {
            sum += combs[i].process(input, dampAlpha)
        }
        var out = sum * (1f / combs.size)
        for (i in allpasses.indices) {
            out = allpasses[i].process(out)
        }
        return out
    }

    fun clear() {
        for (i in combs.indices) combs[i].clear()
        for (i in allpasses.indices) allpasses[i].clear()
    }
}

/** Double-precision DF2T biquad section with denormal and NaN protection. */
internal class DoubleBiquad {
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var z1 = 0.0
    private var z2 = 0.0

    fun setLowPass(sampleRateHz: Int, freqHz: Double, q: Double = BUTTERWORTH_Q) {
        val sr = sampleRateHz.coerceAtLeast(1).toDouble()
        val w0 = 2.0 * PI * freqHz.coerceIn(10.0, sr * 0.45) / sr
        val cs = cos(w0)
        val alpha = sin(w0) / (2.0 * q.coerceAtLeast(0.05))
        val a0 = 1.0 + alpha
        b0 = ((1.0 - cs) * 0.5) / a0
        b1 = (1.0 - cs) / a0
        b2 = ((1.0 - cs) * 0.5) / a0
        a1 = (-2.0 * cs) / a0
        a2 = (1.0 - alpha) / a0
    }

    fun setHighPass(sampleRateHz: Int, freqHz: Double, q: Double = BUTTERWORTH_Q) {
        val sr = sampleRateHz.coerceAtLeast(1).toDouble()
        val w0 = 2.0 * PI * freqHz.coerceIn(10.0, sr * 0.45) / sr
        val cs = cos(w0)
        val alpha = sin(w0) / (2.0 * q.coerceAtLeast(0.05))
        val a0 = 1.0 + alpha
        b0 = ((1.0 + cs) * 0.5) / a0
        b1 = -(1.0 + cs) / a0
        b2 = ((1.0 + cs) * 0.5) / a0
        a1 = (-2.0 * cs) / a0
        a2 = (1.0 - alpha) / a0
    }

    fun setLowShelf(sampleRateHz: Int, freqHz: Double, gainDb: Double, q: Double = BUTTERWORTH_Q) {
        val sr = sampleRateHz.coerceAtLeast(1).toDouble()
        val safeGain = if (gainDb.isFinite()) gainDb else 0.0
        val a = Math.pow(10.0, safeGain / 40.0)
        val w0 = 2.0 * PI * freqHz.coerceIn(10.0, sr * 0.45) / sr
        val cs = cos(w0)
        val alpha = sin(w0) / (2.0 * q.coerceAtLeast(0.05))
        val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1.0) + (a - 1.0) * cs + twoSqrtAAlpha
        b0 = (a * ((a + 1.0) - (a - 1.0) * cs + twoSqrtAAlpha)) / a0
        b1 = (2.0 * a * ((a - 1.0) - (a + 1.0) * cs)) / a0
        b2 = (a * ((a + 1.0) - (a - 1.0) * cs - twoSqrtAAlpha)) / a0
        a1 = (-2.0 * ((a - 1.0) + (a + 1.0) * cs)) / a0
        a2 = ((a + 1.0) + (a - 1.0) * cs - twoSqrtAAlpha) / a0
    }

    fun process(input: Float): Float {
        val x = if (input.isFinite()) input.toDouble() else 0.0
        val y = b0 * x + z1
        z1 = flushDenormalDouble(b1 * x - a1 * y + z2)
        z2 = flushDenormalDouble(b2 * x - a2 * y)
        if (!y.isFinite()) {
            reset()
            return 0f
        }
        return y.toFloat()
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    companion object {
        const val BUTTERWORTH_Q = 0.7071067811865476
    }
}

/**
 * Phase-aligned 4th-order Linkwitz-Riley (LR4) crossover pair.
 * `low + high` sums to exact 0.00 dB flat magnitude across all frequencies.
 */
internal class Lr4Split {
    private val lp1 = DoubleBiquad()
    private val lp2 = DoubleBiquad()
    private val hp1 = DoubleBiquad()
    private val hp2 = DoubleBiquad()
    var lastLow = 0f
        private set
    var lastHigh = 0f
        private set

    fun configure(sampleRateHz: Int, crossoverHz: Double) {
        lp1.setLowPass(sampleRateHz, crossoverHz)
        lp2.setLowPass(sampleRateHz, crossoverHz)
        hp1.setHighPass(sampleRateHz, crossoverHz)
        hp2.setHighPass(sampleRateHz, crossoverHz)
        reset()
    }

    fun split(input: Float) {
        lastLow = lp2.process(lp1.process(input))
        lastHigh = hp2.process(hp1.process(input))
    }

    fun reset() {
        lp1.reset()
        lp2.reset()
        hp1.reset()
        hp2.reset()
        lastLow = 0f
        lastHigh = 0f
    }
}

/**
 * Audiophile 8D / 16D spatializer for the native Float32 output path.
 *
 * Splits each channel through a phase-aligned 150 Hz LR4 crossover so kick and
 * sub-bass stay locked dead center with flat magnitude sum. The mid/high band
 * orbits around the head using unified azimuth geometry, equal-power ILD,
 * spherical-head Woodworth ITD with 4-point cubic Hermite fractional delay,
 * sample-rate-invariant head-shadow filtering, subtle distance air-absorption,
 * and stereo-decorrelated Schroeder/Dattorro reverb (4+4 damped combs + 3+3
 * true unit-magnitude allpasses).
 */
class SpatializationStage {
    @Volatile var mode: SpatializationMode = SpatializationMode.OFF
    /** Movement path the source travels (Classic / Orbit / Figure 8). */
    @Volatile var path: SpatialPath = SpatialPath.CLASSIC
    /** Rotation / swing speed multiplier (0.25x slow .. 3x fast). */
    @Volatile var speedScale: Float = 1f
    /** Effect strength: 1 = full 8D / 16D swirl, lower = subtle, 0 = bypass. */
    @Volatile var intensity: Float = 1f

    private val stateLock = Any()

    private var lastAppliedMode: SpatializationMode = SpatializationMode.OFF
    private var panRad = 0.0
    internal var breatheRad = 0.0
        private set
    private var alternationPhase = 0.0
    private var configuredRateHz = 0

    /** Single-state linear mix progress (0 = dry, 1 = wet), mapped via raised cosine. */
    private var currentMix = 0f

    private var dampAlpha = 0.35f
    private var reverbL: ReverbChannel? = null
    private var reverbR: ReverbChannel? = null

    /** Head-shadow one-pole low-pass state for the rotating core. */
    private var shadowState = 0f

    /** Phase-aligned 150 Hz LR4 crossover keeping bass centered with zero phase twist. */
    private val bassSplitL = Lr4Split()
    private val bassSplitR = Lr4Split()

    /** Mono ring buffer feeding the per-ear cubic Hermite Woodworth ITD taps. */
    private var itdBuf = FloatArray(0)
    private var itdIdx = 0
    private var itdMaxSamples = 0

    private fun ensureInitializedLocked(sampleRateHz: Int) {
        if (sampleRateHz == configuredRateHz && reverbL != null && reverbR != null && itdBuf.isNotEmpty()) {
            return
        }
        configuredRateHz = sampleRateHz
        panRad = 0.0
        breatheRad = 0.0
        alternationPhase = 0.0
        shadowState = 0f
        bassSplitL.configure(sampleRateHz, BASS_SPLIT_HZ)
        bassSplitR.configure(sampleRateHz, BASS_SPLIT_HZ)
        dampAlpha = combDampAlpha(sampleRateHz, REVERB_DAMP_HZ)
        val scale = sampleRateHz / 44_100.0
        val leftCombs = COMB_BASE_DELAYS.map { (it * scale).toInt().coerceAtLeast(1) }.toIntArray()
        val rightCombs = COMB_BASE_DELAYS.map { ((it + STEREO_SPREAD) * scale).toInt().coerceAtLeast(1) }.toIntArray()
        val leftAllpass = ALLPASS_BASE_DELAYS.map { (it * scale).toInt().coerceAtLeast(1) }.toIntArray()
        val rightAllpass = ALLPASS_BASE_DELAYS.map { ((it + STEREO_SPREAD) * scale).toInt().coerceAtLeast(1) }.toIntArray()
        reverbL = ReverbChannel(leftCombs, leftAllpass, COMB_FEEDBACK, ALLPASS_GAIN)
        reverbR = ReverbChannel(rightCombs, rightAllpass, COMB_FEEDBACK, ALLPASS_GAIN)
        // Physical Woodworth limit (~0.656 ms) + margin, with no 96-sample cap so 192/384 kHz work cleanly.
        itdMaxSamples = ceil(MAX_ITD_SECONDS * sampleRateHz).toInt().coerceAtLeast(4) + 4
        itdBuf = FloatArray(itdMaxSamples + 8)
        itdIdx = 0
    }

    private fun clearDspStateLocked() {
        panRad = 0.0
        breatheRad = 0.0
        alternationPhase = 0.0
        shadowState = 0f
        bassSplitL.reset()
        bassSplitR.reset()
        reverbL?.clear()
        reverbR?.clear()
        if (itdBuf.isNotEmpty()) Arrays.fill(itdBuf, 0f)
        itdIdx = 0
    }

    private fun readItdHermite(delaySamples: Float): Float {
        val buf = itdBuf
        val n = buf.size
        if (n < 6) return 0f
        // Common +1 sample causal offset keeps all 4 Catmull-Rom taps strictly in the past at delay = 0.
        val totalDelay = 1f + delaySamples.coerceIn(0f, (n - 4).toFloat())
        val dInt = totalDelay.toInt()
        val frac = totalDelay - dInt
        val w = itdIdx
        val ym1 = buf[(w - (dInt - 1) + n) % n]
        val y0 = buf[(w - dInt + n) % n]
        val y1 = buf[(w - (dInt + 1) + n) % n]
        val y2 = buf[(w - (dInt + 2) + n) % n]
        return flushDenormal(cubicHermite(ym1, y0, y1, y2, frac))
    }

    fun process(output: ByteBuffer, channelCount: Int, sampleRateHz: Int) {
        if (channelCount != 2 || sampleRateHz <= 0) return
        synchronized(stateLock) {
            val activeMode = mode
            if (activeMode != lastAppliedMode) {
                val wasSilent = lastAppliedMode == SpatializationMode.OFF && currentMix <= 0f
                lastAppliedMode = activeMode
                if (wasSilent && activeMode != SpatializationMode.OFF) {
                    // Restart cleanly only when engaging from silence; mid-fade toggles stay continuous.
                    clearDspStateLocked()
                }
            }
            if (activeMode == SpatializationMode.OFF && currentMix <= 0f) {
                return
            }
            ensureInitializedLocked(sampleRateHz)
            val revL = reverbL ?: return
            val revR = reverbR ?: return

            val targetMix = if (activeMode == SpatializationMode.OFF) 0f else 1f
            val engageStep = 1f / (ENGAGE_RAMP_SEC * sampleRateHz).toFloat().coerceAtLeast(1f)
            val releaseStep = 1f / (RELEASE_RAMP_SEC * sampleRateHz).toFloat().coerceAtLeast(1f)

            val pathNow = path
            val speed = speedScale.let { if (it.isFinite()) it.coerceIn(0.25f, 3.0f) else 1f }.toDouble()
            val iWet = intensity.let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
            val spinHz = when {
                pathNow == SpatialPath.FIGURE8 -> 1.0 / 6.0
                pathNow == SpatialPath.ORBIT -> 1.0 / 8.0
                activeMode == SpatializationMode.D8 -> 1.0 / 8.0
                else -> 0.0
            } * speed
            val swingHz = if (pathNow == SpatialPath.CLASSIC && activeMode == SpatializationMode.D16) {
                0.7 * speed
            } else {
                0.0
            }
            val rotationPerFrame = TAU * spinHz / sampleRateHz
            val alternationPerFrame = TAU * swingHz / sampleRateHz
            val maxDelaySamples = itdMaxSamples.toFloat()

            var theta = panRad
            var breathe = breatheRad
            var alt = alternationPhase
            var mix = currentMix
            var shadow = shadowState
            val damp = dampAlpha

            val originalOrder = output.order()
            try {
                output.order(ByteOrder.LITTLE_ENDIAN)
                var pos = output.position()
                val limit = output.limit()
                while (pos + 2 * Float.SIZE_BYTES <= limit) {
                    val l = flushDenormal(output.getFloat(pos))
                    val r = flushDenormal(output.getFloat(pos + Float.SIZE_BYTES))

                    bassSplitL.split(l)
                    bassSplitR.split(r)
                    val monoLow = (bassSplitL.lastLow + bassSplitR.lastLow) * 0.5f
                    val highL = bassSplitL.lastHigh
                    val highR = bassSplitR.lastHigh
                    val monoHigh = (highL + highR) * 0.5f

                    val wetL = revL.process(monoHigh * 0.70f + highL * 0.30f, damp)
                    val wetR = revR.process(monoHigh * 0.70f + highR * 0.30f, damp)

                    val azimuthRad: Double
                    if (rotationPerFrame > 0.0) {
                        azimuthRad = if (pathNow == SpatialPath.FIGURE8) {
                            // Continuous figure-8 crossing front center, dipping behind on both lobes.
                            atan2(sin(theta), 0.35 + 0.65 * cos(2.0 * theta))
                        } else {
                            theta
                        }
                        // Per-frame breath modulation keeps cycle length identical for any buffer size.
                        val step = rotationPerFrame * (1.0 + 0.18 * sin(breathe))
                        theta += step
                        if (theta >= TAU) theta %= TAU
                        breathe += rotationPerFrame * 0.25
                        if (breathe >= TAU) breathe %= TAU
                    } else {
                        azimuthRad = (PI * 0.5) * sin(alt)
                        alt += alternationPerFrame
                        if (alt >= TAU) alt %= TAU
                    }

                    val cue = computeSpatialCue(azimuthRad, sampleRateHz, maxDelaySamples)
                    val shadowAlpha = onePoleAlpha(sampleRateHz, headShadowCutoffHz(cue.behindness))
                    shadow = flushDenormal(shadow + shadowAlpha * (monoHigh - shadow))

                    val airGain = 1f - 0.14f * cue.behindness
                    val shapedCore = shadow * airGain

                    val n = itdBuf.size
                    itdBuf[itdIdx] = shapedCore
                    val coreL = readItdHermite(cue.delayLSamples) * cue.gL * PAN_DEPTH
                    val coreR = readItdHermite(cue.delayRSamples) * cue.gR * PAN_DEPTH
                    itdIdx++
                    if (itdIdx >= n) itdIdx = 0

                    val reverbSend = WET_MIX * (1f + 0.45f * cue.behindness)
                    val spatialL = monoLow * BASS_KEEP + (highL * DRY_BED + coreL + wetL * reverbSend) * WET_BUS_GAIN
                    val spatialR = monoLow * BASS_KEEP + (highR * DRY_BED + coreR + wetR * reverbSend) * WET_BUS_GAIN

                    if (mix < targetMix) {
                        mix = (mix + engageStep).coerceAtMost(targetMix)
                    } else if (mix > targetMix) {
                        mix = (mix - releaseStep).coerceAtLeast(targetMix)
                    }
                    val smoothMix = 0.5f - 0.5f * cos(PI * mix).toFloat()
                    val blend = smoothMix * iWet

                    val outL = softLimitSample(l + (spatialL - l) * blend)
                    val outR = softLimitSample(r + (spatialR - r) * blend)
                    output.putFloat(pos, outL)
                    output.putFloat(pos + Float.SIZE_BYTES, outR)
                    pos += 2 * Float.SIZE_BYTES
                }
            } finally {
                output.order(originalOrder)
            }

            panRad = theta
            breatheRad = breathe
            alternationPhase = alt
            currentMix = mix
            shadowState = shadow
            if (activeMode == SpatializationMode.OFF && currentMix <= 0f) {
                clearDspStateLocked()
            }
        }
    }

    fun reset() {
        synchronized(stateLock) {
            clearDspStateLocked()
            currentMix = 0f
            lastAppliedMode = SpatializationMode.OFF
            configuredRateHz = 0
            reverbL = null
            reverbR = null
            itdBuf = FloatArray(0)
            itdMaxSamples = 0
        }
    }

    private companion object {
        const val TAU = 2.0 * PI
        const val BASS_SPLIT_HZ = 150.0
        const val REVERB_DAMP_HZ = 3500.0
        const val ENGAGE_RAMP_SEC = 0.25
        const val RELEASE_RAMP_SEC = 0.20
        const val STEREO_SPREAD = 23
        const val COMB_FEEDBACK = 0.70f
        const val ALLPASS_GAIN = 0.5f
        const val DRY_BED = 0.45f
        const val PAN_DEPTH = 0.72f
        const val WET_MIX = 0.22f
        const val WET_BUS_GAIN = 0.92f
        const val BASS_KEEP = 0.90f
        val COMB_BASE_DELAYS = intArrayOf(1116, 1188, 1277, 1356)
        val ALLPASS_BASE_DELAYS = intArrayOf(225, 341, 556)
    }
}
