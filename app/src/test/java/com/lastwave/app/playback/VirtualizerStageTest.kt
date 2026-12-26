@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.lastwave.app.playback

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.local.EqualizerSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

class VirtualizerStageTest {

    @Test
    fun engageAndBypassProduceZeroStepCliff() = runTest {
        val sr = 48_000
        val flow = MutableStateFlow(EqualizerSettings(virtualizerEnabled = false, virtualizerStrength = 100))
        val stage = VirtualizerStage(flow, backgroundScope)
        runCurrent()

        val prime = stereoBuffer(480) { i ->
            val l = (sin(2.0 * PI * 1000.0 * i / sr) * 0.5).toFloat()
            val r = (sin(2.0 * PI * 1000.0 * i / sr) * 0.25).toFloat()
            l to r
        }
        stage.process(prime, 2, sr)
        val dryLastL = prime.order(ByteOrder.LITTLE_ENDIAN).getFloat((480 - 1) * 8)

        flow.value = EqualizerSettings(virtualizerEnabled = true, virtualizerStrength = 100)
        runCurrent()
        val engageBuf = stereoBuffer(480) { i ->
            val idx = 480 + i
            val l = (sin(2.0 * PI * 1000.0 * idx / sr) * 0.5).toFloat()
            val r = (sin(2.0 * PI * 1000.0 * idx / sr) * 0.25).toFloat()
            l to r
        }
        val rawFirstL = engageBuf.order(ByteOrder.LITTLE_ENDIAN).getFloat(0)
        stage.process(engageBuf, 2, sr)
        val outFirstL = engageBuf.order(ByteOrder.LITTLE_ENDIAN).getFloat(0)

        // Frame 0 on engage matches dry signal with < 0.02 dB step (no -1.41 dB cliff).
        val stepDb = abs(20.0 * log10(abs(outFirstL / rawFirstL).coerceAtLeast(1e-9f).toDouble()))
        assertThat(stepDb).isLessThan(0.02)
        assertThat(abs(outFirstL - dryLastL)).isLessThan(0.08f)

        // Settle fully over 150 ms, then bypass.
        val settle = stereoBuffer(sr / 4) { i ->
            val idx = 960 + i
            val l = (sin(2.0 * PI * 1000.0 * idx / sr) * 0.5).toFloat()
            val r = (sin(2.0 * PI * 1000.0 * idx / sr) * 0.25).toFloat()
            l to r
        }
        stage.process(settle, 2, sr)
        val beforeBypassL = settle.order(ByteOrder.LITTLE_ENDIAN).getFloat((sr / 4 - 1) * 8)

        flow.value = EqualizerSettings(virtualizerEnabled = false, virtualizerStrength = 100)
        runCurrent()
        val bypassBuf = stereoBuffer(480) { i ->
            val idx = 960 + sr / 4 + i
            val l = (sin(2.0 * PI * 1000.0 * idx / sr) * 0.5).toFloat()
            val r = (sin(2.0 * PI * 1000.0 * idx / sr) * 0.25).toFloat()
            l to r
        }
        stage.process(bypassBuf, 2, sr)
        val afterBypassFirstL = bypassBuf.order(ByteOrder.LITTLE_ENDIAN).getFloat(0)
        assertThat(abs(afterBypassFirstL - beforeBypassL)).isLessThan(0.08f)
    }

    @Test
    fun oppositeEarShortCrossfeedHasZero14msSlapbackCombNotch() = runTest {
        val sr = 48_000
        val flow = MutableStateFlow(EqualizerSettings(virtualizerEnabled = true, virtualizerStrength = 100))
        val stage = VirtualizerStage(flow, backgroundScope)
        runCurrent()

        // Open ramp completely over 150 ms of silence.
        stage.process(ByteBuffer.allocateDirect((sr / 4) * 8).order(ByteOrder.LITTLE_ENDIAN), 2, sr)

        // Unit impulse on LEFT ear only, zeros on RIGHT ear.
        val n = 4096
        val irBuf = stereoBuffer(n) { i -> if (i == 0) 1f to 0f else 0f to 0f }
        stage.process(irBuf, 2, sr)
        irBuf.order(ByteOrder.LITTLE_ENDIAN)
        val outL = DoubleArray(n) { i -> irBuf.getFloat(i * 8).toDouble() }
        val outR = DoubleArray(n) { i -> irBuf.getFloat(i * 8 + 4).toDouble() }

        // No 14 ms (= 672 samples at 48 kHz) same-ear slapback echo on Left.
        var maxSlapbackL = 0.0
        for (i in 500 until 900) {
            maxSlapbackL = maxOf(maxSlapbackL, abs(outL[i]))
        }
        assertThat(maxSlapbackL).isLessThan(1e-4)

        // Opposite-ear LP crossfeed arrives on Right near ~0.45 ms (samples 15..60), NOT at 14 ms.
        var crossfeedPeakSampleR = -1
        var crossfeedPeakValR = 0.0
        for (i in 15 until 100) {
            val v = abs(outR[i])
            if (v > crossfeedPeakValR) {
                crossfeedPeakValR = v
                crossfeedPeakSampleR = i
            }
        }
        assertThat(crossfeedPeakSampleR).isIn(18..50)
        assertThat(crossfeedPeakValR).isGreaterThan(0.001)

        // Check Left channel DFT across 50..1000 Hz has smooth magnitude (no 71.4 Hz comb notches).
        val magsDb = DoubleArray(50) { idx ->
            val f = 50.0 + idx * (950.0 / 49.0)
            val w = 2.0 * PI * f / sr
            var re = 0.0
            var im = 0.0
            for (k in 0 until n) {
                val angle = w * k
                re += outL[k] * cos(angle)
                im -= outL[k] * sin(angle)
            }
            20.0 * log10(sqrt(re * re + im * im).coerceAtLeast(1e-12))
        }
        val rippleDb = magsDb.max() - magsDb.min()
        assertThat(rippleDb).isLessThan(2.5)
    }

    @Test
    fun preservesBassSideBelow150HzWhileWideningMids() = runTest {
        val sr = 48_000
        val flow = MutableStateFlow(EqualizerSettings(virtualizerEnabled = true, virtualizerStrength = 100))
        val stage = VirtualizerStage(flow, backgroundScope)
        runCurrent()

        // Open ramp over 200 ms.
        stage.process(ByteBuffer.allocateDirect((sr / 5) * 8).order(ByteOrder.LITTLE_ENDIAN), 2, sr)

        // Out-of-phase 60 Hz bass (pure side signal): LR4 bass split prevents widening below 150 Hz.
        val bassFrames = sr / 2
        val bassBuf = stereoBuffer(bassFrames) { i ->
            val s = (sin(2.0 * PI * 60.0 * i / sr) * 0.25).toFloat()
            s to -s
        }
        stage.process(bassBuf, 2, sr)
        val bassSideRms = stereoSideTailRms(bassBuf, bassFrames, 8192)
        val inputSideRms = 0.25 / sqrt(2.0)
        val bassGainDb = 20.0 * log10(bassSideRms / inputSideRms)
        assertThat(abs(bassGainDb)).isLessThan(1.5)

        // Out-of-phase 1 kHz mid signal: clearly widened above 150 Hz.
        val midFrames = sr / 2
        val midBuf = stereoBuffer(midFrames) { i ->
            val s = (sin(2.0 * PI * 1000.0 * i / sr) * 0.25).toFloat()
            s to -s
        }
        stage.process(midBuf, 2, sr)
        val midSideRms = stereoSideTailRms(midBuf, midFrames, 8192)
        val midGainDb = 20.0 * log10(midSideRms / inputSideRms)
        assertThat(midGainDb).isGreaterThan(2.0)
    }

    @Test
    fun monoPassesThroughUntouchedAndBypassClearsDelayAndFilterState() = runTest {
        val sr = 48_000
        val flow = MutableStateFlow(EqualizerSettings(virtualizerEnabled = true, virtualizerStrength = 100))
        val stage = VirtualizerStage(flow, backgroundScope)
        runCurrent()

        val monoInput = floatArrayOf(0.1f, -0.25f, 0.7f, -0.8f, 0.33f)
        val monoBuf = ByteBuffer.allocateDirect(monoInput.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        monoInput.forEach { monoBuf.putFloat(it) }
        monoBuf.flip()
        stage.process(monoBuf, 1, sr)
        for (i in monoInput.indices) {
            assertThat(monoBuf.getFloat(i * 4)).isEqualTo(monoInput[i])
        }

        // Drive stereo delay/filter state hot, disable, drain past 40 ms ramp, then re-enable on silence.
        val hot = stereoBuffer(sr / 4) { i ->
            val s = (sin(2.0 * PI * 800.0 * i / sr) * 0.6).toFloat()
            s to -s
        }
        stage.process(hot, 2, sr)

        flow.value = EqualizerSettings(virtualizerEnabled = false, virtualizerStrength = 100)
        runCurrent()
        stage.process(ByteBuffer.allocateDirect((sr / 4) * 8).order(ByteOrder.LITTLE_ENDIAN), 2, sr)

        flow.value = EqualizerSettings(virtualizerEnabled = true, virtualizerStrength = 100)
        runCurrent()
        val silenceTest = ByteBuffer.allocateDirect(4096 * 8).order(ByteOrder.LITTLE_ENDIAN)
        stage.process(silenceTest, 2, sr)
        for (i in 0 until 4096 * 2) {
            assertThat(abs(silenceTest.getFloat(i * 4))).isLessThan(1e-6f)
        }
    }

    @Test
    fun handlesNaNAndInfSafely() = runTest {
        val sr = 48_000
        val flow = MutableStateFlow(EqualizerSettings(virtualizerEnabled = true, virtualizerStrength = 100))
        val stage = VirtualizerStage(flow, backgroundScope)
        runCurrent()

        val hostile = stereoBuffer(4) { i ->
            when (i) {
                0 -> Float.NaN to Float.POSITIVE_INFINITY
                1 -> Float.NEGATIVE_INFINITY to Float.NaN
                2 -> 1e-35f to -1e-35f
                else -> 0.5f to -0.5f
            }
        }
        stage.process(hostile, 2, sr)
        hostile.order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 8) {
            assertThat(hostile.getFloat(i * 4).isFinite()).isTrue()
        }
    }

    private fun stereoBuffer(frames: Int, gen: (Int) -> Pair<Float, Float>): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val (l, r) = gen(i)
            buf.putFloat(l)
            buf.putFloat(r)
        }
        buf.flip()
        return buf
    }

    private fun stereoSideTailRms(buf: ByteBuffer, totalFrames: Int, evalFrames: Int): Double {
        buf.order(ByteOrder.LITTLE_ENDIAN)
        val start = totalFrames - evalFrames
        var sumSq = 0.0
        for (i in start until totalFrames) {
            val l = buf.getFloat(i * 8)
            val r = buf.getFloat(i * 8 + 4)
            val side = 0.5 * (l - r)
            sumSq += side * side
        }
        return sqrt(sumSq / evalFrames)
    }
}
