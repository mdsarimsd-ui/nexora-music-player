package com.lastwave.app.playback

import com.lastwave.app.data.local.EqualizerSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.tanh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Native bass boost for the Float32 chain, replacing the platform BassBoost
 * effect on the native path.
 *
 * Three pieces:
 *  1. A double-precision DF2T low-shelf biquad at 100 Hz (Q 0.707) lifting
 *     everything below the shelf by up to +4 dB, scaled by the equalizer
 *     sheet's Bass boost strength (0-100) with sample-rate-invariant smoothing.
 *  2. A beat punch: a fast/slow envelope pair on the low band; when a kick
 *     or bass note attacks, a short extra lift makes the hit land harder
 *     without raising the average level.
 *  3. A soft DC-blocked second harmonic derived strictly from the <=120 Hz
 *     low-passed bass band (with gentle tanh protection), avoiding full-band
 *     intermodulation distortion.
 *
 * Runs before the virtualizer and the per-song 8D / 16D spatializer; mono
 * sources are processed cleanly; bit-perfect output skips the whole DSP chain.
 */
class BassBoostStage(
    settings: Flow<EqualizerSettings>,
    scope: CoroutineScope,
) {
    @Volatile private var targetGainDb = 0f
    @Volatile private var strength = 0f

    private var appliedGainDb = 0f
    private var lastCoeffGainDb = Float.NaN
    private var wetMix = 0f
    private var coeffFrameCounter = 0

    private var sampleRateHz = 0
    private val shelfL = DoubleBiquad()
    private val shelfR = DoubleBiquad()
    private val harmLowPass = DoubleBiquad()

    private var harmDcState = 0f
    private var harmDcAlpha = 0f
    private var gainAlpha = 0f
    private var wetAlpha = 0f
    private var fastDecay = 0.9965f
    private var slowRise = 0.00002f
    private var punchAlpha = 0f
    private var fastEnv = 0f
    private var slowEnv = 0f
    private var punch = 0f

    init {
        scope.launch {
            settings.collect { s ->
                val clamped = s.bassStrength.coerceIn(0, 100) / 100f
                strength = clamped
                targetGainDb = if (s.bassEnabled && clamped > 0f) clamped * MAX_BOOST_DB else 0f
            }
        }
    }

    private fun clearState() {
        shelfL.reset()
        shelfR.reset()
        harmLowPass.reset()
        harmDcState = 0f
        fastEnv = 0f
        slowEnv = 0f
        punch = 0f
        appliedGainDb = 0f
        lastCoeffGainDb = Float.NaN
        wetMix = 0f
        coeffFrameCounter = 0
    }

    private fun updateShelfCoefficients(gainDb: Float) {
        if (sampleRateHz <= 0) return
        shelfL.setLowShelf(sampleRateHz, BASS_SHELF_HZ, gainDb.toDouble(), DoubleBiquad.BUTTERWORTH_Q)
        shelfR.setLowShelf(sampleRateHz, BASS_SHELF_HZ, gainDb.toDouble(), DoubleBiquad.BUTTERWORTH_Q)
        lastCoeffGainDb = gainDb
    }

    fun process(output: ByteBuffer, channelCount: Int, sampleRateHz: Int) {
        if (sampleRateHz <= 0 || channelCount <= 0) return
        if (sampleRateHz != this.sampleRateHz) {
            this.sampleRateHz = sampleRateHz
            clearState()
            harmLowPass.setLowPass(sampleRateHz, HARMONIC_LP_HZ, DoubleBiquad.BUTTERWORTH_Q)
            harmDcAlpha = onePoleAlpha(sampleRateHz, HARMONIC_DC_HP_HZ)
            gainAlpha = timeConstantAlpha(sampleRateHz, GAIN_SMOOTH_SEC)
            wetAlpha = timeConstantAlpha(sampleRateHz, WET_SMOOTH_SEC)
            fastDecay = exp(-1.0 / (0.006 * sampleRateHz)).toFloat()
            slowRise = timeConstantAlpha(sampleRateHz, 0.250)
            punchAlpha = timeConstantAlpha(sampleRateHz, PUNCH_SMOOTH_SEC)
            updateShelfCoefficients(0f)
        }

        val targetGain = targetGainDb
        val activeTarget = targetGain > 0.01f
        if (!activeTarget && wetMix <= 0f && appliedGainDb <= 0.01f) {
            return
        }
        val targetWet = if (activeTarget) 1f else 0f
        val punchStrength = strength
        val harmonicAmount = 0.03f * punchStrength
        val isStereo = channelCount == 2

        val originalOrder = output.order()
        try {
            output.order(ByteOrder.LITTLE_ENDIAN)
            var p = output.position()
            val limit = output.limit()
            if (isStereo) {
                while (p + 2 * Float.SIZE_BYTES <= limit) {
                    val l = flushDenormal(output.getFloat(p))
                    val r = flushDenormal(output.getFloat(p + Float.SIZE_BYTES))

                    appliedGainDb += (targetGain - appliedGainDb) * gainAlpha
                    wetMix += (targetWet - wetMix) * wetAlpha
                    if (coeffFrameCounter++ >= COEFF_UPDATE_FRAMES ||
                        !lastCoeffGainDb.isFinite() ||
                        abs(appliedGainDb - lastCoeffGainDb) > 0.02f
                    ) {
                        coeffFrameCounter = 0
                        updateShelfCoefficients(appliedGainDb)
                    }

                    val shelfOutL = shelfL.process(l)
                    val shelfOutR = shelfR.process(r)
                    val mono = (l + r) * 0.5f
                    val lowBand = harmLowPass.process(mono)
                    val absLow = abs(lowBand)
                    fastEnv = flushDenormal(if (absLow > fastEnv) absLow else absLow + (fastEnv - absLow) * fastDecay)
                    slowEnv = flushDenormal(slowEnv + (fastEnv - slowEnv) * slowRise)
                    val onset = (fastEnv - slowEnv).coerceAtLeast(0f) / (slowEnv + 0.05f)
                    punch = flushDenormal(punch + ((onset.coerceAtMost(1.0f) * 0.35f) - punch) * punchAlpha)
                    val extra = 1f + punch * punchStrength * 0.05f

                    // True even 2nd harmonic strictly from the <=120 Hz bass band, DC-blocked at 40 Hz.
                    val squared = lowBand * lowBand
                    harmDcState = flushDenormal(harmDcState + harmDcAlpha * (squared - harmDcState))
                    val harmEven = squared - harmDcState
                    val harm = tanh((harmEven * 2.5).coerceIn(-6.0, 6.0)).toFloat() * harmonicAmount

                    val smoothWet = 0.5f - 0.5f * cos(PI * wetMix.coerceIn(0f, 1f)).toFloat()
                    val wetComp = 1f - 0.06f * smoothWet
                    val wetL = (shelfOutL * extra + harm) * wetComp
                    val wetR = (shelfOutR * extra + harm) * wetComp
                    output.putFloat(p, flushDenormal(l + (wetL - l) * smoothWet))
                    output.putFloat(p + Float.SIZE_BYTES, flushDenormal(r + (wetR - r) * smoothWet))
                    p += 2 * Float.SIZE_BYTES
                }
            } else {
                val frameBytes = channelCount * Float.SIZE_BYTES
                while (p + frameBytes <= limit) {
                    var sum = 0f
                    for (ch in 0 until channelCount) {
                        sum += flushDenormal(output.getFloat(p + ch * Float.SIZE_BYTES))
                    }
                    val x = sum / channelCount

                    appliedGainDb += (targetGain - appliedGainDb) * gainAlpha
                    wetMix += (targetWet - wetMix) * wetAlpha
                    if (coeffFrameCounter++ >= COEFF_UPDATE_FRAMES ||
                        !lastCoeffGainDb.isFinite() ||
                        abs(appliedGainDb - lastCoeffGainDb) > 0.02f
                    ) {
                        coeffFrameCounter = 0
                        updateShelfCoefficients(appliedGainDb)
                    }

                    val shelfOut = shelfL.process(x)
                    val lowBand = harmLowPass.process(x)
                    val absLow = abs(lowBand)
                    fastEnv = flushDenormal(if (absLow > fastEnv) absLow else absLow + (fastEnv - absLow) * fastDecay)
                    slowEnv = flushDenormal(slowEnv + (fastEnv - slowEnv) * slowRise)
                    val onset = (fastEnv - slowEnv).coerceAtLeast(0f) / (slowEnv + 0.05f)
                    punch = flushDenormal(punch + ((onset.coerceAtMost(1.0f) * 0.35f) - punch) * punchAlpha)
                    val extra = 1f + punch * punchStrength * 0.05f

                    val squared = lowBand * lowBand
                    harmDcState = flushDenormal(harmDcState + harmDcAlpha * (squared - harmDcState))
                    val harmEven = squared - harmDcState
                    val harm = tanh((harmEven * 2.5).coerceIn(-6.0, 6.0)).toFloat() * harmonicAmount

                    val smoothWet = 0.5f - 0.5f * cos(PI * wetMix.coerceIn(0f, 1f)).toFloat()
                    val wetComp = 1f - 0.06f * smoothWet
                    val wet = (shelfOut * extra + harm) * wetComp
                    val out = flushDenormal(x + (wet - x) * smoothWet)
                    for (ch in 0 until channelCount) {
                        output.putFloat(p + ch * Float.SIZE_BYTES, out)
                    }
                    p += frameBytes
                }
            }
            if (!activeTarget && wetMix < BYPASS_EPSILON && appliedGainDb < 0.01f) {
                clearState()
                updateShelfCoefficients(0f)
            }
        } finally {
            output.order(originalOrder)
        }
    }

    private companion object {
        const val BASS_SHELF_HZ = 100.0
        const val MAX_BOOST_DB = 4.0f
        const val HARMONIC_LP_HZ = 120.0
        const val HARMONIC_DC_HP_HZ = 40.0
        const val GAIN_SMOOTH_SEC = 0.045
        const val WET_SMOOTH_SEC = 0.030
        const val PUNCH_SMOOTH_SEC = 0.012
        const val COEFF_UPDATE_FRAMES = 32
        const val BYPASS_EPSILON = 1.0e-4f
    }
}
