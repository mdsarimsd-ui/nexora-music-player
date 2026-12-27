package com.lastwave.app.playback

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.local.EqualizerSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test

class BassBoostStageTest {

    private fun allocateStereoFloatBuffer(frames: Int): ByteBuffer =
        ByteBuffer.allocate(frames * 8).order(ByteOrder.LITTLE_ENDIAN)

    private fun goertzelMagnitude(
        samples: FloatArray,
        sampleRateHz: Int,
        targetHz: Double,
    ): Double {
        var cosSum = 0.0
        var sinSum = 0.0
        val w = 2.0 * PI * targetHz / sampleRateHz
        for (i in samples.indices) {
            cosSum += samples[i] * cos(w * i)
            sinSum += samples[i] * sin(w * i)
        }
        return (2.0 / samples.size) * sqrt(cosSum * cosSum + sinSum * sinSum)
    }

    @Test
    fun bassBoostLifts60HzWhilePreservingVocalPurityAndZeroDcOffset() = runBlocking {
        val sr = 48_000
        val chunkFrames = 480 // 10 ms real-world audio frame chunks
        val numChunks = 100   // 1.0 s total
        val totalFrames = chunkFrames * numChunks
        val steadyStartFrame = totalFrames / 2
        val flow = MutableStateFlow(EqualizerSettings(bassEnabled = true, bassStrength = 100))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val stage = BassBoostStage(flow, scope)
            val steadySamples = ArrayList<Float>(totalFrames - steadyStartFrame)
            var dcSum = 0.0
            var sampleIndex = 0
            repeat(numChunks) {
                val buf = allocateStereoFloatBuffer(chunkFrames)
                for (i in 0 until chunkFrames) {
                    val t = (sampleIndex + i).toDouble() / sr
                    val bass60 = 0.30 * sin(2.0 * PI * 60.0 * t)
                    val vocal2800 = 0.30 * sin(2.0 * PI * 2800.0 * t)
                    val x = (bass60 + vocal2800).toFloat()
                    buf.putFloat(i * 8, x)
                    buf.putFloat(i * 8 + 4, x)
                }
                stage.process(buf, 2, sr)
                for (i in 0 until chunkFrames) {
                    val globalIdx = sampleIndex + i
                    if (globalIdx >= steadyStartFrame) {
                        val l = buf.getFloat(i * 8)
                        steadySamples.add(l)
                        dcSum += l
                    }
                }
                sampleIndex += chunkFrames
            }

            val steadyLeft = steadySamples.toFloatArray()
            val dcMean = dcSum / steadyLeft.size
            val bassMag = goertzelMagnitude(steadyLeft, sr, 60.0)
            val vocalFundMag = goertzelMagnitude(steadyLeft, sr, 2800.0)
            val vocalSecondHarmonic = goertzelMagnitude(steadyLeft, sr, 5600.0)
            val vocalIntermod = goertzelMagnitude(steadyLeft, sr, 2860.0)

            // 60 Hz bass genuinely boosted well above dry 0.30 amplitude (+4 dB shelf + punch).
            assertThat(bassMag).isGreaterThan(0.41)
            // 2.8 kHz vocal remains intact with virtually zero harmonic distortion or bass-AM pumping.
            assertThat(vocalFundMag).isWithin(0.025).of(0.288)
            assertThat(vocalSecondHarmonic).isLessThan(0.002)
            assertThat(vocalIntermod).isLessThan(0.002)
            assertThat(abs(dcMean)).isLessThan(0.001)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun bassBoostSettlesCleanlyToBypassWhenDisabledAndResets() = runBlocking {
        val sr = 48_000
        val flow = MutableStateFlow(EqualizerSettings(bassEnabled = true, bassStrength = 100))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val stage = BassBoostStage(flow, scope)
            val warmup = allocateStereoFloatBuffer(2048)
            for (i in 0 until 2048) {
                val v = (0.3 * sin(2.0 * PI * 70.0 * i / sr)).toFloat()
                warmup.putFloat(i * 8, v)
                warmup.putFloat(i * 8 + 4, v)
            }
            stage.process(warmup, 2, sr)

            flow.value = EqualizerSettings(bassEnabled = false, bassStrength = 100)
            // Run sufficient frames/buffers for exponential fade to settle to exact bypass.
            repeat(80) {
                val step = allocateStereoFloatBuffer(512)
                for (i in 0 until 512) {
                    val v = (0.25 * sin(2.0 * PI * 1000.0 * i / sr)).toFloat()
                    step.putFloat(i * 8, v)
                    step.putFloat(i * 8 + 4, v)
                }
                stage.process(step, 2, sr)
            }
            stage.reset()

            val check = allocateStereoFloatBuffer(256)
            val expected = FloatArray(256)
            for (i in 0 until 256) {
                val v = (0.4 * sin(2.0 * PI * 440.0 * i / sr)).toFloat()
                expected[i] = v
                check.putFloat(i * 8, v)
                check.putFloat(i * 8 + 4, v)
            }
            stage.process(check, 2, sr)
            for (i in 0 until 256) {
                assertThat(check.getFloat(i * 8)).isEqualTo(expected[i])
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hot808BassHeadroomDampPreventsMudAndMidrangeDistortion() = runBlocking {
        val sr = 48_000
        val chunkFrames = 480
        val numChunks = 100 // 1.0 s full-scale 808 + synth lead
        val flow = MutableStateFlow(EqualizerSettings(bassEnabled = true, bassStrength = 100))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val stage = BassBoostStage(flow, scope)
            var steadyPeak = 0f
            val steadyMidSamples = ArrayList<Float>(chunkFrames * 40)
            var sampleIdx = 0
            repeat(numChunks) { chunk ->
                val buf = allocateStereoFloatBuffer(chunkFrames)
                for (i in 0 until chunkFrames) {
                    val t = (sampleIdx + i).toDouble() / sr
                    val x = (0.78 * sin(2.0 * PI * 50.0 * t) + 0.18 * sin(2.0 * PI * 2400.0 * t)).toFloat()
                    buf.putFloat(i * 8, x)
                    buf.putFloat(i * 8 + 4, x)
                }
                stage.process(buf, 2, sr)
                if (chunk >= 60) {
                    for (i in 0 until chunkFrames) {
                        val l = buf.getFloat(i * 8)
                        steadyPeak = maxOf(steadyPeak, abs(l))
                        steadyMidSamples.add(l)
                    }
                }
                sampleIdx += chunkFrames
            }

            val arr = steadyMidSamples.toFloatArray()
            val imLower = goertzelMagnitude(arr, sr, 2350.0)
            val imUpper = goertzelMagnitude(arr, sr, 2450.0)
            // Overload damping restrains sub-bass boost instead of slamming 1.5x+ into clippers.
            assertThat(steadyPeak).isLessThan(1.22f)
            assertThat(imLower).isLessThan(0.002)
            assertThat(imUpper).isLessThan(0.002)
        } finally {
            scope.cancel()
        }
    }
}
