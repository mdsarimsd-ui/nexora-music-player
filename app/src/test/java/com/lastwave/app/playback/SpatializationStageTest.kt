package com.lastwave.app.playback

import com.google.common.truth.Truth.assertThat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Test

class SpatializationStageTest {

    @Test
    fun allpassDiffuserHasFlatMagnitudeResponseAcrossAudioBand() {
        val sampleRate = 48_000.0
        val configs = listOf(225 to 0.5f, 341 to 0.6f, 556 to 0.7f)
        val n = 32_768
        val testFreqs = DoubleArray(80) { i ->
            20.0 * Math.pow(20_000.0 / 20.0, i / 79.0)
        }
        for ((delay, gain) in configs) {
            val allpass = AllpassDiffuser(delay, gain)
            val ir = DoubleArray(n) { i ->
                allpass.process(if (i == 0) 1f else 0f).toDouble()
            }
            val totalEnergy = ir.sumOf { it * it }
            assertThat(totalEnergy).isWithin(1e-4).of(1.0)

            for (freq in testFreqs) {
                val w = 2.0 * PI * freq / sampleRate
                var re = 0.0
                var im = 0.0
                for (k in 0 until n) {
                    val sample = ir[k]
                    if (sample == 0.0) continue
                    val angle = w * k
                    re += sample * cos(angle)
                    im -= sample * sin(angle)
                }
                val magDb = 20.0 * log10(sqrt(re * re + im * im))
                assertThat(abs(magDb)).isLessThan(0.01)
            }
        }
    }

    @Test
    fun combDampingAndHeadShadowCutoffsAreSampleRateInvariant() {
        val rates = intArrayOf(44_100, 48_000, 96_000, 192_000)
        for (sr in rates) {
            val dampAlpha = combDampAlpha(sr, 3500.0)
            val combMinus3dBFreq = findOnePoleMinus3dBFreqHz(sr, dampAlpha, 500.0, 10_000.0)
            assertThat(combMinus3dBFreq).isWithin(350.0).of(3500.0)

            val backCutoff = headShadowCutoffHz(1.0f)
            assertThat(backCutoff).isWithin(1.0).of(2200.0)
            val shadowAlpha = onePoleAlpha(sr, backCutoff)
            val shadowMinus3dBFreq = findOnePoleMinus3dBFreqHz(sr, shadowAlpha, 300.0, 8_000.0)
            assertThat(shadowMinus3dBFreq).isWithin(220.0).of(2200.0)
        }
    }

    @Test
    fun woodworthItdScalesInMillisecondsWithout96SampleCap() {
        val rates = intArrayOf(44_100, 48_000, 96_000, 192_000, 384_000)
        val expectedMs = woodworthItdSeconds(PI * 0.5) * 1000.0
        assertThat(expectedMs).isWithin(0.02).of(0.656)
        for (sr in rates) {
            val maxDelaySamples = (ceil(MAX_ITD_SECONDS * sr).toInt().coerceAtLeast(4) + 4).toFloat()
            val cueRight = computeSpatialCue(PI * 0.5, sr, maxDelaySamples)
            val delayMs = cueRight.delayLSamples * 1000.0 / sr
            assertThat(delayMs).isWithin(0.01).of(expectedMs)
            assertThat(cueRight.delayRSamples).isEqualTo(0f)
        }
    }

    @Test
    fun breatheRadCyclePeriodIsInvariantAcrossBufferSizes() {
        val sr = 48_000
        val bufferSizes = intArrayOf(128, 512, 1024, 4096)
        val totalFrames = sr * 8 // 8.0 seconds -> exactly 1/4 of 32 s breath cycle = PI/2 rad
        val results = DoubleArray(bufferSizes.size)
        bufferSizes.forEachIndexed { idx, bufFrames ->
            val stage = SpatializationStage().apply {
                mode = SpatializationMode.D8
                path = SpatialPath.ORBIT
                speedScale = 1f
                intensity = 1f
            }
            var done = 0
            while (done < totalFrames) {
                val chunk = minOf(bufFrames, totalFrames - done)
                val buf = allocateStereoFloatBuffer(chunk) { frame ->
                    val s = sin(2.0 * PI * 440.0 * (done + frame) / sr).toFloat() * 0.4f
                    s to s
                }
                stage.process(buf, 2, sr)
                done += chunk
            }
            results[idx] = stage.breatheRad
            assertThat(stage.breatheRad).isWithin(0.01).of(PI * 0.5)
        }
        val spread = results.max() - results.min()
        assertThat(spread).isLessThan(1e-5)
    }

    @Test
    fun panningContinuityAndItdSignHoldAcrossAllModesAndPaths() {
        val sr = 48_000
        val maxDelay = (ceil(MAX_ITD_SECONDS * sr).toInt() + 4).toFloat()
        for (deg in -180 until 180) {
            val az = deg * PI / 180.0
            val cue = computeSpatialCue(az, sr, maxDelay)
            val power = cue.gL * cue.gL + cue.gR * cue.gR
            assertThat(power).isWithin(1e-5f).of(1.0f)
            if (cue.gR > cue.gL + 1e-4f) {
                assertThat(cue.delayLSamples).isGreaterThan(cue.delayRSamples)
                assertThat(cue.delayRSamples).isEqualTo(0f)
            } else if (cue.gL > cue.gR + 1e-4f) {
                assertThat(cue.delayRSamples).isGreaterThan(cue.delayLSamples)
                assertThat(cue.delayLSamples).isEqualTo(0f)
            }
        }

        val combos = listOf(
            SpatializationMode.D8 to SpatialPath.CLASSIC,
            SpatializationMode.D8 to SpatialPath.ORBIT,
            SpatializationMode.D8 to SpatialPath.FIGURE8,
            SpatializationMode.D16 to SpatialPath.CLASSIC,
            SpatializationMode.D16 to SpatialPath.ORBIT,
            SpatializationMode.D16 to SpatialPath.FIGURE8,
        )
        val windowFrames = sr / 4 // 250 ms windows across 8.0 s full orbit
        for ((modeVal, pathVal) in combos) {
            val stage = SpatializationStage().apply {
                mode = modeVal
                path = pathVal
                speedScale = 1f
                intensity = 1f
            }
            var minRatio = Float.POSITIVE_INFINITY
            var maxRatio = 0f
            for (w in 0 until 32) {
                val buf = allocateStereoFloatBuffer(windowFrames) { frame ->
                    val t = (w * windowFrames + frame).toDouble() / sr
                    val s = (sin(2.0 * PI * 1000.0 * t) * 0.4).toFloat()
                    s to s
                }
                stage.process(buf, 2, sr)
                var sumL = 0.0
                var sumR = 0.0
                buf.order(ByteOrder.LITTLE_ENDIAN)
                for (frame in 0 until windowFrames) {
                    val l = buf.getFloat(frame * 8)
                    val r = buf.getFloat(frame * 8 + 4)
                    assertThat(l.isFinite()).isTrue()
                    assertThat(r.isFinite()).isTrue()
                    assertThat(abs(l)).isLessThan(1.0f)
                    assertThat(abs(r)).isLessThan(1.0f)
                    sumL += l * l
                    sumR += r * r
                }
                val rmsL = sqrt(sumL / windowFrames).toFloat()
                val rmsR = sqrt(sumR / windowFrames).toFloat()
                // No dead zone where both ears go flat/quiet.
                assertThat(maxOf(rmsL, rmsR)).isGreaterThan(0.15f)
                if (w >= 2) { // past 250 ms engage ramp
                    val ratio = rmsL / rmsR.coerceAtLeast(1e-6f)
                    if (ratio < minRatio) minRatio = ratio
                    if (ratio > maxRatio) maxRatio = ratio
                }
            }
            assertThat(maxRatio).isGreaterThan(1.15f)
            assertThat(minRatio).isLessThan(0.87f)
        }
    }

    @Test
    fun midFadeTogglesProduceNoSampleClicksOrMutes() {
        val sr = 48_000
        val chunkFrames = 480 // 10 ms
        val stage = SpatializationStage().apply {
            mode = SpatializationMode.OFF
            path = SpatialPath.ORBIT
            intensity = 1f
        }
        var prevL = 0f
        var prevR = 0f
        var maxJump = 0f
        var frameGlobal = 0
        var finalRms = 0.0
        for (chunk in 0 until 60) {
            when (chunk) {
                2 -> stage.mode = SpatializationMode.D8
                6 -> stage.mode = SpatializationMode.OFF
                10 -> stage.mode = SpatializationMode.D8
                14 -> stage.mode = SpatializationMode.OFF
                18 -> stage.mode = SpatializationMode.D16
            }
            val buf = allocateStereoFloatBuffer(chunkFrames) { i ->
                val s = (sin(2.0 * PI * 440.0 * (frameGlobal + i) / sr) * 0.5).toFloat()
                s to s
            }
            stage.process(buf, 2, sr)
            buf.order(ByteOrder.LITTLE_ENDIAN)
            var sumSq = 0.0
            for (i in 0 until chunkFrames) {
                val l = buf.getFloat(i * 8)
                val r = buf.getFloat(i * 8 + 4)
                if (frameGlobal + i > 0) {
                    maxJump = maxOf(maxJump, abs(l - prevL), abs(r - prevR))
                }
                prevL = l
                prevR = r
                sumSq += 0.5 * (l * l + r * r)
            }
            if (chunk == 59) finalRms = sqrt(sumSq / chunkFrames)
            frameGlobal += chunkFrames
        }
        assertThat(maxJump).isLessThan(0.05f)
        assertThat(finalRms).isGreaterThan(0.20)
    }

    @Test
    fun lr4BassSplitSumsFlatAcrossAudioBand() {
        val sr = 48_000
        val split = Lr4Split().apply { configure(sr, 150.0) }
        val n = 4096
        val ir = DoubleArray(n) { i ->
            split.split(if (i == 0) 1f else 0f)
            (split.lastLow + split.lastHigh).toDouble()
        }
        val testFreqs = DoubleArray(60) { i -> 20.0 * Math.pow(20_000.0 / 20.0, i / 59.0) }
        for (f in testFreqs) {
            val w = 2.0 * PI * f / sr
            var re = 0.0
            var im = 0.0
            for (k in 0 until n) {
                val angle = w * k
                re += ir[k] * cos(angle)
                im -= ir[k] * sin(angle)
            }
            val magDb = 20.0 * log10(sqrt(re * re + im * im))
            assertThat(abs(magDb)).isLessThan(0.05)
        }
    }

    @Test
    fun handlesNaNInfSubnormalsAndFullScaleWhiteNoiseSafely() {
        val sr = 48_000
        val stage = SpatializationStage().apply {
            mode = SpatializationMode.D8
            path = SpatialPath.ORBIT
            intensity = 1f
        }
        val hostile = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN)
        val hostileValues = floatArrayOf(
            Float.NaN, Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY, Float.NaN,
            1e-35f, -1e-35f,
            1.0f, -1.0f,
        )
        hostileValues.forEach { hostile.putFloat(it) }
        hostile.flip()
        stage.process(hostile, 2, sr)
        for (i in 0 until hostileValues.size) {
            val v = hostile.getFloat(i * 4)
            assertThat(v.isFinite()).isTrue()
            assertThat(abs(v)).isLessThan(1.0f)
        }

        // 10 seconds of full-scale white noise.
        var seed = 0x12345678
        fun nextSample(): Float {
            seed = seed xor (seed shl 13)
            seed = seed xor (seed ushr 17)
            seed = seed xor (seed shl 5)
            return ((seed ushr 8) / 8388608.0f) - 1.0f
        }
        val chunkFrames = 2048
        val totalFrames = sr * 10
        var done = 0
        while (done < totalFrames) {
            val chunk = minOf(chunkFrames, totalFrames - done)
            val buf = allocateStereoFloatBuffer(chunk) { nextSample() to nextSample() }
            stage.process(buf, 2, sr)
            buf.order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until chunk * 2) {
                val v = buf.getFloat(i * 4)
                assertThat(v.isFinite()).isTrue()
                assertThat(abs(v)).isLessThan(1.0f)
            }
            done += chunk
        }
    }

    @Test
    fun softLimitSampleMatchesC2ContractAndHandlesNonFinite() {
        assertThat(softLimitSample(Float.NaN)).isEqualTo(0f)
        assertThat(softLimitSample(Float.POSITIVE_INFINITY)).isEqualTo(0f)
        assertThat(softLimitSample(Float.NEGATIVE_INFINITY)).isEqualTo(0f)
        assertThat(softLimitSample(0f)).isEqualTo(0f)
        assertThat(softLimitSample(0.89f)).isEqualTo(0.89f)
        assertThat(softLimitSample(-0.90f)).isEqualTo(-0.90f)

        var prev = Float.NEGATIVE_INFINITY
        val step = 0.001f
        var x = -4.0f
        while (x <= 4.0001f) {
            val y = softLimitSample(x)
            assertThat(y.isFinite()).isTrue()
            assertThat(abs(y)).isLessThan(SOFT_LIMIT_CEILING)
            if (prev.isFinite()) {
                assertThat(y).isAtLeast(prev)
                assertThat((y - prev) / step).isAtMost(1.001f)
            }
            prev = y
            x += step
        }
    }

    @Test
    fun concurrentProcessAndResetIsThreadSafe() {
        val stage = SpatializationStage().apply {
            mode = SpatializationMode.D8
            path = SpatialPath.ORBIT
            intensity = 1f
        }
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val keepRunning = java.util.concurrent.atomic.AtomicBoolean(true)
        val audioThread = thread {
            try {
                val buf = allocateStereoFloatBuffer(512) { 0.3f to -0.3f }
                while (keepRunning.get()) {
                    buf.clear()
                    stage.process(buf, 2, 48_000)
                    buf.order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until 1024) {
                        val v = buf.getFloat(i * 4)
                        if (!v.isFinite() || abs(v) >= 1.0f) {
                            error("Invalid sample $v")
                        }
                    }
                }
            } catch (t: Throwable) {
                errors += t
            }
        }
        val controlThread = thread {
            try {
                var i = 0
                while (keepRunning.get()) {
                    stage.mode = if (i % 2 == 0) SpatializationMode.D8 else SpatializationMode.D16
                    stage.path = SpatialPath.entries[i % SpatialPath.entries.size]
                    if (i % 10 == 0) stage.reset()
                    i++
                    Thread.sleep(1)
                }
            } catch (t: Throwable) {
                errors += t
            }
        }
        Thread.sleep(250)
        keepRunning.set(false)
        audioThread.join(2000)
        controlThread.join(2000)
        assertThat(errors).isEmpty()
    }

    private fun allocateStereoFloatBuffer(
        frames: Int,
        generator: (Int) -> Pair<Float, Float>,
    ): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 2 * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val (l, r) = generator(i)
            buf.putFloat(l)
            buf.putFloat(r)
        }
        buf.flip()
        return buf
    }

    private fun onePoleMagnitude(alpha: Float, sampleRate: Int, freqHz: Double): Double {
        val a = 1.0 - alpha.toDouble()
        val w = 2.0 * PI * freqHz / sampleRate
        val num = alpha.toDouble()
        val den = sqrt(1.0 + a * a - 2.0 * a * cos(w))
        return num / den
    }

    private fun findOnePoleMinus3dBFreqHz(
        sampleRate: Int,
        alpha: Float,
        loHz: Double,
        hiHz: Double,
    ): Double {
        var lo = loHz
        var hi = hiHz
        val target = 1.0 / sqrt(2.0)
        repeat(40) {
            val mid = 0.5 * (lo + hi)
            if (onePoleMagnitude(alpha, sampleRate, mid) > target) {
                lo = mid
            } else {
                hi = mid
            }
        }
        return 0.5 * (lo + hi)
    }
}
