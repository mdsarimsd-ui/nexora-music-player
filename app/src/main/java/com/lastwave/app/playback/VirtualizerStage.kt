package com.lastwave.app.playback

import com.lastwave.app.data.local.EqualizerSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Audiophile 3D surround (virtualizer) for the native Float32 chain.
 *
 * Combines:
 *  - Phase-aligned 150 Hz LR4 crossover keeping sub-bass (<150 Hz) untouched at
 *    unity gain with zero phase cancellation or notch.
 *  - High-passed (>150 Hz) M/S width expansion plus true interaural 0.45 ms
 *    head-shadowed low-pass (~700 Hz) crossfeed from each opposite channel
 *    (never same-ear Haas slapback).
 *  - Smooth sample-rate-invariant raised-cosine wet/dry ramp with zero engage
 *    or bypass step, clearing all delay and filter states on disable.
 *
 * Runs before the per-song 8D / 16D spatializer; mono sources pass through
 * untouched, and bit-perfect output skips the whole DSP chain.
 */
class VirtualizerStage(
    settings: Flow<EqualizerSettings>,
    scope: CoroutineScope,
) {
    @Volatile private var amount = 0f

    private var sampleRateHz = 0
    private var delayFromR = FloatArray(0)
    private var delayFromL = FloatArray(0)
    private var delayIdx = 0
    private var crossfeedDelaySamples = 0f
    private var crossfeedLpAlpha = 0.1f
    private var cfStateL = 0f
    private var cfStateR = 0f
    private val midSplit = Lr4Split()
    private val sideSplit = Lr4Split()
    private var currentMix = 0f
    private var mixStep = 0f
    private var smoothedStrength = 0f
    private var strengthAlpha = 0f

    init {
        scope.launch {
            settings.collect { s ->
                amount = if (s.virtualizerEnabled) s.virtualizerStrength.coerceIn(0, 100) / 100f else 0f
            }
        }
    }

    private fun clearState() {
        if (delayFromR.isNotEmpty()) Arrays.fill(delayFromR, 0f)
        if (delayFromL.isNotEmpty()) Arrays.fill(delayFromL, 0f)
        delayIdx = 0
        cfStateL = 0f
        cfStateR = 0f
        midSplit.reset()
        sideSplit.reset()
        currentMix = 0f
        smoothedStrength = 0f
    }

    private fun readLinear(buf: FloatArray, delaySamples: Float): Float {
        val n = buf.size
        if (n < 3) return 0f
        val d = delaySamples.coerceIn(0f, (n - 2).toFloat())
        val d0 = d.toInt()
        val frac = d - d0
        val i0 = (delayIdx - d0 + n) % n
        val i1 = (delayIdx - d0 - 1 + n) % n
        return buf[i0] * (1f - frac) + buf[i1] * frac
    }

    fun process(output: ByteBuffer, channelCount: Int, sampleRateHz: Int) {
        if (channelCount != 2 || sampleRateHz <= 0) return
        if (sampleRateHz != this.sampleRateHz) {
            this.sampleRateHz = sampleRateHz
            crossfeedDelaySamples = (CROSSFEED_DELAY_SEC * sampleRateHz).toFloat().coerceAtLeast(1f)
            val bufSize = ceil(crossfeedDelaySamples).toInt() + 4
            delayFromR = FloatArray(bufSize)
            delayFromL = FloatArray(bufSize)
            crossfeedLpAlpha = onePoleAlpha(sampleRateHz, CROSSFEED_LP_HZ)
            midSplit.configure(sampleRateHz, BASS_MONO_HZ)
            sideSplit.configure(sampleRateHz, BASS_MONO_HZ)
            mixStep = 1f / (RAMP_SEC * sampleRateHz).toFloat().coerceAtLeast(1f)
            strengthAlpha = timeConstantAlpha(sampleRateHz, STRENGTH_SMOOTH_SEC)
            clearState()
        }

        val targetStrength = amount.let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
        val activeTarget = targetStrength > 0f
        if (!activeTarget && currentMix <= 0f) {
            return
        }
        val targetMix = if (activeTarget) 1f else 0f

        val originalOrder = output.order()
        try {
            output.order(ByteOrder.LITTLE_ENDIAN)
            var p = output.position()
            val limit = output.limit()
            val n = delayFromR.size
            while (p + 2 * Float.SIZE_BYTES <= limit) {
                val l = flushDenormal(output.getFloat(p))
                val r = flushDenormal(output.getFloat(p + Float.SIZE_BYTES))

                val mid = (l + r) * 0.5f
                val side = (l - r) * 0.5f
                midSplit.split(mid)
                sideSplit.split(side)

                val lowL = midSplit.lastLow + sideSplit.lastLow
                val lowR = midSplit.lastLow - sideSplit.lastLow
                val highLIn = midSplit.lastHigh + sideSplit.lastHigh
                val highRIn = midSplit.lastHigh - sideSplit.lastHigh

                // Opposite-ear interaural feed on the >150 Hz band: right feeds left ear's crossfeed, left feeds right ear's.
                delayFromR[delayIdx] = highRIn
                delayFromL[delayIdx] = highLIn
                val delayedR = readLinear(delayFromR, crossfeedDelaySamples)
                val delayedL = readLinear(delayFromL, crossfeedDelaySamples)
                delayIdx++
                if (delayIdx >= n) delayIdx = 0

                cfStateL = flushDenormal(cfStateL + crossfeedLpAlpha * (delayedR - cfStateL))
                cfStateR = flushDenormal(cfStateR + crossfeedLpAlpha * (delayedL - cfStateR))

                if (currentMix < targetMix) {
                    currentMix = (currentMix + mixStep).coerceAtMost(targetMix)
                } else if (currentMix > targetMix) {
                    currentMix = (currentMix - mixStep).coerceAtLeast(targetMix)
                }
                smoothedStrength = flushDenormal(smoothedStrength + (targetStrength - smoothedStrength) * strengthAlpha)

                val widen = 1f + smoothedStrength * MAX_WIDTH_BOOST
                val feed = smoothedStrength * MAX_CROSSFEED
                val levelComp = 1f / (1f + 0.14f * smoothedStrength)
                val highLOut = (midSplit.lastHigh + sideSplit.lastHigh * widen + cfStateL * feed) * levelComp
                val highROut = (midSplit.lastHigh - sideSplit.lastHigh * widen + cfStateR * feed) * levelComp
                val wetL = lowL + highLOut
                val wetR = lowR + highROut

                // Raised-cosine crossfade keeps correlated signals flat (no +3 dB mid-fade bump).
                val smoothMix = 0.5f - 0.5f * cos(PI * currentMix).toFloat()
                output.putFloat(p, flushDenormal(l + (wetL - l) * smoothMix))
                output.putFloat(p + Float.SIZE_BYTES, flushDenormal(r + (wetR - r) * smoothMix))
                p += 2 * Float.SIZE_BYTES
            }
            if (!activeTarget && currentMix <= 0f) {
                clearState()
            }
        } finally {
            output.order(originalOrder)
        }
    }

    private companion object {
        const val CROSSFEED_DELAY_SEC = 0.00045 // 0.45 ms interaural delay (0.3-0.65 ms range)
        const val CROSSFEED_LP_HZ = 700.0
        const val BASS_MONO_HZ = 150.0
        const val MAX_WIDTH_BOOST = 0.65f
        const val MAX_CROSSFEED = 0.22f
        const val RAMP_SEC = 0.040
        const val STRENGTH_SMOOTH_SEC = 0.030
    }
}
