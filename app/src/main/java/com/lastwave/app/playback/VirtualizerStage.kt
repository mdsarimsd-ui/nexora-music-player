package com.lastwave.app.playback

import com.lastwave.app.data.local.EqualizerSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.tanh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Float32 3D surround virtualizer running before the 8D / 16D spatializer.
 *
 * Uses a mono-bass-anchored (<135 Hz) mid/side matrix paired with band-limited
 * (180 Hz .. 4.2 kHz) asymmetric cross-ear acoustic Haas reflections through
 * first-order allpass diffusers, giving wide out-of-head stereo staging without
 * comb-filter ringing, sub-bass phase cancellation, or vocal hollowness.
 */
class VirtualizerStage(
    settings: Flow<EqualizerSettings>,
    scope: CoroutineScope,
) {
    @Volatile
    private var targetAmount = 0f

    private var smoothAmount = 0f
    private var configuredRate = 0
    private var smoothAlpha = 0.01f
    private var bassAnchorAlpha = 0.01f
    private var crossHpfAlpha = 0.02f
    private var wallLpfAlpha = 0.35f

    private var delayLenL = 0
    private var delayLenR = 0
    private var delayFromR = FloatArray(0) // feeds Left ear acoustic cross-reflection
    private var delayFromL = FloatArray(0) // feeds Right ear acoustic cross-reflection
    private var writePosL = 0
    private var writePosR = 0

    private var sideBassLp = 0f
    private var crossBassLpL = 0f
    private var crossBassLpR = 0f
    private var apStateL = 0f
    private var apStateR = 0f
    private var wallLpL = 0f
    private var wallLpR = 0f
    private var dirty = false

    init {
        scope.launch {
            settings.collect { s ->
                val raw = if (s.virtualizerEnabled) {
                    s.virtualizerStrength.coerceIn(0, 100) / 100f
                } else {
                    0f
                }
                targetAmount = if (raw > 0f) raw.pow(1.15f) else 0f
            }
        }
    }

    fun process(output: ByteBuffer, channelCount: Int, sampleRateHz: Int) {
        if (channelCount != 2 || sampleRateHz <= 0) return

        val goal = targetAmount
        if (goal <= 0f && smoothAmount < 1e-4f) {
            smoothAmount = 0f
            if (dirty) reset()
            return
        }

        ensureConfigured(sampleRateHz)

        val buf = output.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val startByte = buf.position()
        val frameCount = buf.remaining() / 8
        if (frameCount <= 0) return

        dirty = true
        val sAlpha = smoothAlpha
        val bAlpha = bassAnchorAlpha
        val hAlpha = crossHpfAlpha
        val wAlpha = wallLpfAlpha
        val bufFromR = delayFromR
        val bufFromL = delayFromL
        val lenR = delayLenR
        val lenL = delayLenL
        val apG = ALLPASS_COEFF

        var smooth = smoothAmount
        var pL = writePosL
        var pR = writePosR
        var bassLp = sideBassLp
        var cbLpL = crossBassLpL
        var cbLpR = crossBassLpR
        var apL = apStateL
        var apR = apStateR
        var lpL = wallLpL
        var lpR = wallLpR

        var byteIdx = startByte
        for (i in 0 until frameCount) {
            smooth += (goal - smooth) * sAlpha
            val inL = buf.getFloat(byteIdx)
            val inR = buf.getFloat(byteIdx + 4)

            val mid = (inL + inR) * 0.5f
            val side = (inL - inR) * 0.5f

            // Keep sub-bass/low-bass centered; only widen mids & highs cleanly.
            bassLp += (side - bassLp) * bAlpha
            val sideHigh = side - bassLp

            // High-pass (>180 Hz) the cross-ear reflection feed so low bass never goes out-of-phase.
            cbLpL += (inL - cbLpL) * hAlpha
            cbLpR += (inR - cbLpR) * hAlpha
            val hiFeedL = inL - cbLpL
            val hiFeedR = inR - cbLpR

            // Contralateral acoustic Haas early reflection with Schroeder diffusion + HF damping.
            val delayedR = bufFromR[pR]
            val delayedL = bufFromL[pL]
            bufFromR[pR] = hiFeedR
            bufFromL[pL] = hiFeedL
            pR = if (pR + 1 >= lenR) 0 else pR + 1
            pL = if (pL + 1 >= lenL) 0 else pL + 1

            val apOutL = -apG * delayedR + apL
            apL = delayedR + apG * apOutL
            val apOutR = -apG * delayedL + apR
            apR = delayedL + apG * apOutR

            lpL += (apOutL - lpL) * wAlpha
            lpR += (apOutR - lpR) * wAlpha

            // Out-of-phase cross ambience adds spatial halo without hollowing center vocals in mono.
            val widen = 1f + 0.80f * smooth
            val ambMix = 0.23f * smooth
            val eqMakeup = 1f / (1f + 0.14f * smooth)

            var outL = (mid + bassLp + sideHigh * widen + lpL * ambMix) * eqMakeup
            var outR = (mid - bassLp - sideHigh * widen - lpR * ambMix) * eqMakeup

            outL = softLimit(outL)
            outR = softLimit(outR)

            buf.putFloat(byteIdx, outL)
            buf.putFloat(byteIdx + 4, outR)
            byteIdx += 8
        }

        smoothAmount = smooth
        writePosL = pL
        writePosR = pR
        sideBassLp = bassLp
        crossBassLpL = cbLpL
        crossBassLpR = cbLpR
        apStateL = apL
        apStateR = apR
        wallLpL = lpL
        wallLpR = lpR
    }

    fun reset() {
        if (delayFromR.isNotEmpty()) delayFromR.fill(0f)
        if (delayFromL.isNotEmpty()) delayFromL.fill(0f)
        writePosL = 0
        writePosR = 0
        sideBassLp = 0f
        crossBassLpL = 0f
        crossBassLpR = 0f
        apStateL = 0f
        apStateR = 0f
        wallLpL = 0f
        wallLpR = 0f
        smoothAmount = 0f
        dirty = false
    }

    private fun ensureConfigured(sampleRateHz: Int) {
        if (configuredRate == sampleRateHz && delayFromR.isNotEmpty() && delayFromL.isNotEmpty()) return
        configuredRate = sampleRateHz
        smoothAlpha = 1f - exp((-1.0 / (0.022 * sampleRateHz))).toFloat()
        bassAnchorAlpha = (1.0 - exp(-2.0 * PI * 135.0 / sampleRateHz)).toFloat().coerceIn(0.0005f, 0.5f)
        crossHpfAlpha = (1.0 - exp(-2.0 * PI * 180.0 / sampleRateHz)).toFloat().coerceIn(0.0005f, 0.5f)
        wallLpfAlpha = (1.0 - exp(-2.0 * PI * 4200.0 / sampleRateHz)).toFloat().coerceIn(0.01f, 0.9f)

        // Asymmetric prime-like early reflection lengths (11.3 ms and 16.7 ms) avoid comb peaks.
        val targetR = ((sampleRateHz * 0.0113f).toInt().coerceAtLeast(16)) or 1
        val targetL = ((sampleRateHz * 0.0167f).toInt().coerceAtLeast(24)) or 1
        delayLenR = targetR
        delayLenL = targetL
        delayFromR = FloatArray(targetR)
        delayFromL = FloatArray(targetL)
        writePosL = 0
        writePosR = 0
        sideBassLp = 0f
        crossBassLpL = 0f
        crossBassLpR = 0f
        apStateL = 0f
        apStateR = 0f
        wallLpL = 0f
        wallLpR = 0f
    }

    private fun softLimit(x: Float): Float {
        val a = if (x >= 0f) x else -x
        if (a <= 0.985f) return x
        val excess = a - 0.985f
        val limited = 0.985f + 0.015f * tanh((excess / 0.015f).toDouble()).toFloat()
        return if (x >= 0f) limited else -limited
    }

    private companion object {
        const val ALLPASS_COEFF = 0.45f
    }
}
