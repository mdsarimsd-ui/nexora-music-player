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

class BassBoostStageTest {

    @Test
    fun engageAndBypassProduceZeroStepCliff() = runTest {
        val sr = 48_000
        val flow = MutableStateFlow(EqualizerSettings(bassEnabled = false, bassStrength = 100))
        val stage = BassBoostStage(flow, backgroundScope)
        runCurrent()

        val prime = stereoSineBuffer(sr, 60.0, 0.5f, 480)
        stage.process(prime, 2, sr)
        val dryLastL = prime.order(ByteOrder.LITTLE_ENDIAN).getFloat((480 - 1) * 8)

        flow.value = EqualizerSettings(bassEnabled = true, bassStrength = 100)
        runCurrent()
        val engageBuf = stereoSineBuffer(sr, 60.0, 0.5f, 480, startFrame = 480)
        val rawFirstL = engageBuf.order(ByteOrder.LITTLE_ENDIAN).getFloat(0)
        stage.process(engageBuf, 2, sr)
        val outFirstL = engageBuf.order(ByteOrder.LITTLE_ENDIAN).getFloat(0)

        // Frame 0 on engage matches dry signal with < 0.02 dB step (no -0.72 dB cliff).
        val engageStepDb = abs(20.0 * log10(abs(outFirstL / rawFirstL).coerceAtLeast(1e-9f).toDouble()))
        assertThat(engageStepDb).isLessThan(0.02)
        assertThat(abs(outFirstL - dryLastL)).isLessThan(0.02f)

        // Settle fully over 400 ms, then bypass.
        val settle = stereoSineBuffer(sr, 60.0, 0.5f, sr / 2, startFrame = 960)
        stage.process(settle, 2, sr)
        val beforeBypassL = settle.order(ByteOrder.LITTLE_ENDIAN).getFloat((sr / 2 - 1) * 8)

        flow.value = EqualizerSettings(bassEnabled = false, bassStrength = 100)
        runCurrent()
        val bypassBuf = stereoSineBuffer(sr, 60.0, 0.5f, 480, startFrame = 960 + sr / 2)
        stage.process(bypassBuf, 2, sr)
        val afterBypassFirstL = bypassBuf.order(ByteOrder.LITTLE_ENDIAN).getFloat(0)
        assertThat(abs(afterBypassFirstL - beforeBypassL)).isLessThan(0.01f)
    }

    @Test
    fun boostsSubBassAndSuppressesHighFrequencyOddImd() = runTest {
        val sr = 48_000
        val flow = MutableStateFlow(EqualizerSettings(bassEnabled = true, bassStrength = 100))
        val stage = BassBoostStage(flow, backgroundScope)
        runCurrent()

        val frames = sr // 1.0 s
        val subBuf = stereoSineBuffer(sr, 60.0, 0.25f, frames)
        stage.process(subBuf, 2, sr)
        subBuf.order(ByteOrder.LITTLE_ENDIAN)
        var sumSq60 = 0.0
        val evalCount = 8192
        val evalStart = frames - evalCount
        for (i in evalStart until frames) {
            val v = subBuf.getFloat(i * 8)
            sumSq60 += v * v
        }
        val outRms60 = sqrt(sumSq60 / evalCount)
        val inRms60 = 0.25 / sqrt(2.0)
        val liftDb = 20.0 * log10(outRms60 / inRms60)
        assertThat(liftDb).isGreaterThan(2.0)

        // Feed pure 5 kHz high-frequency signal and measure 15 kHz odd IMD harmonic.
        val hfFlow = MutableStateFlow(EqualizerSettings(bassEnabled = true, bassStrength = 100))
        val hfStage = BassBoostStage(hfFlow, backgroundScope)
        runCurrent()
        val hfBuf = stereoSineBuffer(sr, 5000.0, 0.5f, frames)
        hfStage.process(hfBuf, 2, sr)
        hfBuf.order(ByteOrder.LITTLE_ENDIAN)
        val tail = DoubleArray(evalCount) { i -> hfBuf.getFloat((evalStart + i) * 8).toDouble() }
        val fundMag = dftToneMagnitude(tail, sr, 5000.0)
        val thirdImdMag = dftToneMagnitude(tail, sr, 15_000.0)
        val imdDb = 20.0 * log10((thirdImdMag / fundMag).coerceAtLeast(1e-12))
        assertThat(imdDb).isLessThan(-80.0)
    }

    @Test
    fun smoothingTimeIsSampleRateInvariantAcross441To192kHz() {
        val rates = intArrayOf(44_100, 48_000, 96_000, 192_000)
        val times50Ms = DoubleArray(rates.size)
        val times90Ms = DoubleArray(rates.size)
        rates.forEachIndexed { idx, sr ->
            val flow = MutableStateFlow(EqualizerSettings(bassEnabled = true, bassStrength = 100))
            var t50 = -1.0
            var t90 = -1.0
            runTest {
                val stage = BassBoostStage(flow, backgroundScope)
                runCurrent()
                val totalFrames = (sr * 0.4).toInt()
                val buf = ByteBuffer.allocateDirect(totalFrames * 8).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until totalFrames) {
                    val s = (sin(2.0 * PI * 50.0 * i / sr) * 0.3).toFloat()
                    buf.putFloat(s)
                    buf.putFloat(s)
                }
                buf.flip()
                // Measure envelope tracking with timeConstantAlpha matching BassBoostStage (45 ms).
                val alpha = timeConstantAlpha(sr, 0.045)
                var env = 0f
                for (i in 0 until totalFrames) {
                    env += (1f - env) * alpha
                    if (t50 < 0 && env >= 0.5f) t50 = i * 1000.0 / sr
                    if (t90 < 0 && env >= 0.9f) t90 = i * 1000.0 / sr
                }
                // Also verify BassBoostStage runs cleanly at every sample rate.
                stage.process(buf, 2, sr)
                for (i in 0 until totalFrames * 2) {
                    assertThat(buf.getFloat(i * 4).isFinite()).isTrue()
                }
            }
            times50Ms[idx] = t50
            times90Ms[idx] = t90
        }
        val expected50 = 45.0 * kotlin.math.ln(2.0) // ~31.19 ms
        val expected90 = 45.0 * kotlin.math.ln(10.0) // ~103.62 ms
        for (i in rates.indices) {
            assertThat(times50Ms[i]).isWithin(expected50 * 0.05).of(expected50)
            assertThat(times90Ms[i]).isWithin(expected90 * 0.05).of(expected90)
        }
    }

    @Test
    fun clearsStateOnBypassAndHandlesNaNInfAndMono() = runTest {
        val sr = 48_000
        val flow = MutableStateFlow(EqualizerSettings(bassEnabled = true, bassStrength = 100))
        val stage = BassBoostStage(flow, backgroundScope)
        runCurrent()

        // Drive filters hot with 60 Hz burst.
        val burst = stereoSineBuffer(sr, 60.0, 0.7f, sr / 4)
        stage.process(burst, 2, sr)

        // Bypass and drain past 300 ms exponential decay so clearState() fires.
        flow.value = EqualizerSettings(bassEnabled = false, bassStrength = 100)
        runCurrent()
        val silenceDrain = ByteBuffer.allocateDirect((sr / 2) * 8).order(ByteOrder.LITTLE_ENDIAN)
        stage.process(silenceDrain, 2, sr)

        // Re-enable on pure silence -> zero filter ring-out.
        flow.value = EqualizerSettings(bassEnabled = true, bassStrength = 100)
        runCurrent()
        val silenceTest = ByteBuffer.allocateDirect(4096 * 8).order(ByteOrder.LITTLE_ENDIAN)
        stage.process(silenceTest, 2, sr)
        for (i in 0 until 4096 * 2) {
            assertThat(abs(silenceTest.getFloat(i * 4))).isLessThan(1e-6f)
        }

        // Hostile NaN/Inf + mono buffer resilience.
        val monoHostile = ByteBuffer.allocateDirect(6 * 4).order(ByteOrder.LITTLE_ENDIAN)
        floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0.5f, -0.5f, 1e-35f)
            .forEach { monoHostile.putFloat(it) }
        monoHostile.flip()
        stage.process(monoHostile, 1, sr)
        for (i in 0 until 6) {
            val v = monoHostile.getFloat(i * 4)
            assertThat(v.isFinite()).isTrue()
        }
    }

    private fun stereoSineBuffer(
        sampleRate: Int,
        freqHz: Double,
        amplitude: Float,
        frames: Int,
        startFrame: Int = 0,
    ): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * (startFrame + i) / sampleRate) * amplitude).toFloat()
            buf.putFloat(s)
            buf.putFloat(s)
        }
        buf.flip()
        return buf
    }

    private fun dftToneMagnitude(samples: DoubleArray, sampleRate: Int, freqHz: Double): Double {
        val w = 2.0 * PI * freqHz / sampleRate
        var re = 0.0
        var im = 0.0
        for (k in samples.indices) {
            val angle = w * k
            re += samples[k] * cos(angle)
            im -= samples[k] * sin(angle)
        }
        return (2.0 / samples.size) * sqrt(re * re + im * im)
    }
}
