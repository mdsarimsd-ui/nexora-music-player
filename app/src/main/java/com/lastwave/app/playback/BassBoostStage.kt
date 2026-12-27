package com.lastwave.app.playback

import com.lastwave.app.data.local.EqualizerSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Native bass boost for the Float32 chain, replacing the platform BassBoost
 * effect that the native path never reached.
 *
 * Three pieces, from the classic bass-enhancement recipe:
 *  1. A low-shelf biquad at 100 Hz (Q 0.707) lifting everything below the
 *     shelf by up to +6 dB, scaled by the equalizer sheet's Bass boost
 *     strength (0-100). Coefficients are rebuilt from a smoothed gain so
 *     moving the slider never clicks.
 *  2. A beat punch: a fast/slow envelope pair on the boosted low band; when
 *     a kick or bass note attacks, a short extra lift (about 150 ms) makes
 *     the hit land harder without raising the average level.
 *  3. A soft second harmonic of the low band, so small speakers are heard
 *     reproducing bass they cannot physically produce.
 *
 * Runs before the virtualizer and the per-song 8D / 16D spatializer; mono
 * sources are processed on both channels identically; bit-perfect output
 * skips the whole DSP chain.
 */
class BassBoostStage(
    settings: Flow<EqualizerSettings>,
    scope: CoroutineScope,
) {
    @Volatile private var targetStrength = 0f
    private var smoothedStrength = 0f
    private var appliedGainDb = 0f

    private var sampleRateHz = 0

    // Low-shelf EQ on L/R (100 Hz, Q = 0.707, up to +4 dB).
    private var b0 = 1f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f
    private var x1L = 0f
    private var x2L = 0f
    private var y1L = 0f
    private var y2L = 0f
    private var x1R = 0f
    private var x2R = 0f
    private var y1R = 0f
    private var y2R = 0f

    // 120 Hz 2nd-order Butterworth LPF extracting ONLY bass for transient punch & harmonics
    // so midrange vocals and treble never get intermodulation distortion or snare pumping.
    private var lpB0 = 0f
    private var lpB1 = 0f
    private var lpB2 = 0f
    private var lpA1 = 0f
    private var lpA2 = 0f
    private var lpX1 = 0f
    private var lpX2 = 0f
    private var lpY1 = 0f
    private var lpY2 = 0f

    // One-pole 35 Hz DC blocker & 250 Hz LPF shaping the generated virtual bass harmonics.
    private var dcPrevIn = 0f
    private var dcPrevOut = 0f
    private var dcCoef = 0.995f
    private var harmLpState = 0f
    private var harmLpAlpha = 0.03f

    private var fastEnv = 0f
    private var slowEnv = 0f
    private var bassHeadroomEnv = 0f
    private var punch = 0f
    private var fastDecay = 0.9965f
    private var slowRise = 0.00008f
    private var headroomDecay = 0.9998f

    init {
        scope.launch {
            settings.collect { s ->
                val raw = s.bassStrength.coerceIn(0, 100) / 100f
                targetStrength = if (s.bassEnabled && raw > 0f) raw else 0f
            }
        }
    }

    fun reset() {
        x1L = 0f; x2L = 0f; y1L = 0f; y2L = 0f
        x1R = 0f; x2R = 0f; y1R = 0f; y2R = 0f
        lpX1 = 0f; lpX2 = 0f; lpY1 = 0f; lpY2 = 0f
        dcPrevIn = 0f; dcPrevOut = 0f; harmLpState = 0f
        fastEnv = 0f; slowEnv = 0f; bassHeadroomEnv = 0f; punch = 0f
    }

    private fun configureSampleRate(sr: Int) {
        sampleRateHz = sr
        fastDecay = Math.exp(-1.0 / (0.008 * sr)).toFloat()
        slowRise = (1.0 / (0.250 * sr)).toFloat()
        headroomDecay = Math.exp(-1.0 / (0.180 * sr)).toFloat()
        dcCoef = Math.exp(-2.0 * Math.PI * HARMONIC_DC_BLOCK_HZ / sr).toFloat()
        harmLpAlpha = (1.0 - Math.exp(-2.0 * Math.PI * HARMONIC_LP_HZ / sr)).toFloat()

        val wLp = (2.0 * Math.PI * BASS_EXTRACT_HZ / sr).toFloat()
        val cosLp = kotlin.math.cos(wLp)
        val alphaLp = kotlin.math.sin(wLp) * 0.5f * kotlin.math.sqrt(2f)
        val a0Lp = 1f + alphaLp
        lpB0 = ((1f - cosLp) * 0.5f) / a0Lp
        lpB1 = (1f - cosLp) / a0Lp
        lpB2 = lpB0
        lpA1 = (-2f * cosLp) / a0Lp
        lpA2 = (1f - alphaLp) / a0Lp
    }

    private fun rebuildCoefficients(gainDb: Float) {
        val sr = sampleRateHz
        if (sr <= 0) return
        val a = Math.pow(10.0, gainDb / 40.0).toFloat()
        val w0 = (2.0 * Math.PI * BASS_SHELF_HZ / sr).toFloat()
        val cosW0 = kotlin.math.cos(w0)
        val alpha = kotlin.math.sin(w0) * 0.5f * kotlin.math.sqrt(2f)
        val sqrtA = kotlin.math.sqrt(a)
        val a0 = (a + 1) + (a - 1) * cosW0 + 2 * sqrtA * alpha
        b0 = (a * ((a + 1) - (a - 1) * cosW0 + 2 * sqrtA * alpha)) / a0
        b1 = (2 * a * ((a - 1) - (a + 1) * cosW0)) / a0
        b2 = (a * ((a + 1) - (a - 1) * cosW0 - 2 * sqrtA * alpha)) / a0
        a1 = (-2 * ((a - 1) + (a + 1) * cosW0)) / a0
        a2 = ((a + 1) + (a - 1) * cosW0 - 2 * sqrtA * alpha) / a0
    }

    fun process(output: ByteBuffer, channelCount: Int, sampleRateHz: Int) {
        if (sampleRateHz <= 0 || channelCount <= 0) return
        if (sampleRateHz != this.sampleRateHz) {
            configureSampleRate(sampleRateHz)
            rebuildCoefficients(appliedGainDb)
        }
        val frames = (output.remaining() / (channelCount * Float.SIZE_BYTES)).coerceAtLeast(1)
        val dtSec = frames.toDouble() / sampleRateHz
        val rampAlpha = (1.0 - kotlin.math.exp(-dtSec / 0.06)).toFloat().coerceIn(0.02f, 1.0f)

        val goalStrength = targetStrength
        if (kotlin.math.abs(goalStrength - smoothedStrength) > 0.002f) {
            smoothedStrength += (goalStrength - smoothedStrength) * rampAlpha
        } else {
            smoothedStrength = goalStrength
        }
        // Taper shelf gain smoothly when sub-bass is already booming (e.g. 0 dBFS 808s/phonk).
        val shelfOverloadScale = (0.48f / maxOf(0.48f, bassHeadroomEnv)).coerceIn(0.45f, 1.0f)
        val targetGainDb = smoothedStrength * MAX_SHELF_GAIN_DB * shelfOverloadScale
        if (kotlin.math.abs(targetGainDb - appliedGainDb) > 0.02f) {
            appliedGainDb += (targetGainDb - appliedGainDb) * rampAlpha
            rebuildCoefficients(appliedGainDb)
        } else {
            appliedGainDb = targetGainDb
        }

        val active = smoothedStrength > 0.002f || appliedGainDb > 0.02f || targetStrength > 0.002f
        if (!active) {
            if (fastEnv != 0f || slowEnv != 0f || bassHeadroomEnv != 0f || y1L != 0f || y1R != 0f) reset()
            return
        }

        val s = smoothedStrength
        val punchScale = s * 0.14f
        val harmAmount = 0.035f * s
        // Smooth headroom trim prevents sudden level step when toggling off cleanly.
        val makeupTrim = 1f - 0.04f * s
        val isStereo = channelCount == 2
        val originalOrder = output.order()
        try {
            output.order(ByteOrder.LITTLE_ENDIAN)
            var p = output.position()
            val limit = output.limit()
            if (isStereo) {
                while (p + 2 * Float.SIZE_BYTES <= limit) {
                    val l = output.getFloat(p)
                    val r = output.getFloat(p + Float.SIZE_BYTES)

                    val shelfL = b0 * l + b1 * x1L + b2 * x2L - a1 * y1L - a2 * y2L
                    x2L = x1L; x1L = l; y2L = y1L; y1L = shelfL
                    val shelfR = b0 * r + b1 * x1R + b2 * x2R - a1 * y1R - a2 * y2R
                    x2R = x1R; x1R = r; y2R = y1R; y1R = shelfR

                    val mono = (shelfL + shelfR) * 0.5f
                    val bandLow = lpB0 * mono + lpB1 * lpX1 + lpB2 * lpX2 - lpA1 * lpY1 - lpA2 * lpY2
                    lpX2 = lpX1; lpX1 = mono; lpY2 = lpY1; lpY1 = bandLow

                    val absLow = kotlin.math.abs(bandLow)
                    fastEnv = if (absLow > fastEnv) absLow else absLow + (fastEnv - absLow) * fastDecay
                    slowEnv += (fastEnv - slowEnv) * slowRise
                    bassHeadroomEnv = if (absLow > bassHeadroomEnv) {
                        absLow
                    } else {
                        absLow + (bassHeadroomEnv - absLow) * headroomDecay
                    }
                    val overloadDamp = if (bassHeadroomEnv > 0.48f) {
                        (0.48f / bassHeadroomEnv).coerceIn(0.25f, 1.0f)
                    } else {
                        1f
                    }
                    val onset = (fastEnv - slowEnv).coerceAtLeast(0f) / (slowEnv + 0.04f)
                    punch += ((onset.coerceAtMost(1.0f) * 0.45f) - punch) * 0.10f
                    val punchAdd = bandLow * (punch * punchScale * overloadDamp)

                    // Soft-bounded asymmetric harmonic strictly from sub-120 Hz, DC-blocked & band-limited.
                    val boundedLow = bandLow / (1f + absLow * 1.6f)
                    val rawHarm = boundedLow * absLow * (harmAmount * overloadDamp)
                    val dcFreeHarm = rawHarm - dcPrevIn + dcCoef * dcPrevOut
                    dcPrevIn = rawHarm
                    dcPrevOut = dcFreeHarm
                    harmLpState += (dcFreeHarm - harmLpState) * harmLpAlpha

                    val extraLow = punchAdd + harmLpState
                    output.putFloat(p, (shelfL + extraLow) * makeupTrim)
                    output.putFloat(p + Float.SIZE_BYTES, (shelfR + extraLow) * makeupTrim)
                    p += 2 * Float.SIZE_BYTES
                }
            } else {
                while (p + Float.SIZE_BYTES <= limit) {
                    val x = output.getFloat(p)
                    val shelf = b0 * x + b1 * x1L + b2 * x2L - a1 * y1L - a2 * y2L
                    x2L = x1L; x1L = x; y2L = y1L; y1L = shelf

                    val bandLow = lpB0 * shelf + lpB1 * lpX1 + lpB2 * lpX2 - lpA1 * lpY1 - lpA2 * lpY2
                    lpX2 = lpX1; lpX1 = shelf; lpY2 = lpY1; lpY1 = bandLow

                    val absLow = kotlin.math.abs(bandLow)
                    fastEnv = if (absLow > fastEnv) absLow else absLow + (fastEnv - absLow) * fastDecay
                    slowEnv += (fastEnv - slowEnv) * slowRise
                    bassHeadroomEnv = if (absLow > bassHeadroomEnv) {
                        absLow
                    } else {
                        absLow + (bassHeadroomEnv - absLow) * headroomDecay
                    }
                    val overloadDamp = if (bassHeadroomEnv > 0.48f) {
                        (0.48f / bassHeadroomEnv).coerceIn(0.25f, 1.0f)
                    } else {
                        1f
                    }
                    val onset = (fastEnv - slowEnv).coerceAtLeast(0f) / (slowEnv + 0.04f)
                    punch += ((onset.coerceAtMost(1.0f) * 0.45f) - punch) * 0.10f
                    val punchAdd = bandLow * (punch * punchScale * overloadDamp)

                    val boundedLow = bandLow / (1f + absLow * 1.6f)
                    val rawHarm = boundedLow * absLow * (harmAmount * overloadDamp)
                    val dcFreeHarm = rawHarm - dcPrevIn + dcCoef * dcPrevOut
                    dcPrevIn = rawHarm
                    dcPrevOut = dcFreeHarm
                    harmLpState += (dcFreeHarm - harmLpState) * harmLpAlpha

                    output.putFloat(p, (shelf + punchAdd + harmLpState) * makeupTrim)
                    p += Float.SIZE_BYTES
                }
            }
        } finally {
            output.order(originalOrder)
        }
    }

    private companion object {
        const val BASS_SHELF_HZ = 100f
        const val MAX_SHELF_GAIN_DB = 4f
        const val BASS_EXTRACT_HZ = 120f
        const val HARMONIC_DC_BLOCK_HZ = 35f
        const val HARMONIC_LP_HZ = 250f
    }
}
