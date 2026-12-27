package com.lastwave.app.playback

import com.google.common.truth.Truth.assertThat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Test

class SpatializationStageTest {

    private fun allocateStereoFloatBuffer(frames: Int, direct: Boolean = false): ByteBuffer {
        val bytes = frames * 8
        val buf = if (direct) ByteBuffer.allocateDirect(bytes) else ByteBuffer.allocate(bytes)
        return buf.order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun writeStereoTone(
        buf: ByteBuffer,
        frames: Int,
        sampleRateHz: Int,
        freqL: Double,
        freqR: Double = freqL,
        ampL: Float = 0.45f,
        ampR: Float = 0.45f,
        startSample: Int = 0,
    ) {
        for (i in 0 until frames) {
            val t = (startSample + i).toDouble() / sampleRateHz
            val l = (sin(2.0 * PI * freqL * t) * ampL).toFloat()
            val r = (sin(2.0 * PI * freqR * t) * ampR).toFloat()
            buf.putFloat(i * 8, l)
            buf.putFloat(i * 8 + 4, r)
        }
    }

    private fun rmsRange(buf: ByteBuffer, startFrame: Int, endFrame: Int): Pair<Double, Double> {
        var sumL = 0.0
        var sumR = 0.0
        val count = (endFrame - startFrame).coerceAtLeast(1)
        for (i in startFrame until endFrame) {
            val l = buf.getFloat(i * 8).toDouble()
            val r = buf.getFloat(i * 8 + 4).toDouble()
            sumL += l * l
            sumR += r * r
        }
        return sqrt(sumL / count) to sqrt(sumR / count)
    }

    @Test
    fun offModeIsBitExactBypassEvenOnDirectBuffersWithOffsetPosition() {
        val stage = SpatializationStage()
        stage.mode = SpatializationMode.OFF
        val prefixBytes = 16
        val frames = 1024
        val buf = ByteBuffer.allocateDirect(prefixBytes + frames * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until prefixBytes / 4) buf.putFloat(i * 4, 0.1234f)
        buf.position(prefixBytes)
        for (i in 0 until frames) {
            val v = sin(2.0 * PI * 1000.0 * i / 48000.0).toFloat() * 0.5f
            buf.putFloat(prefixBytes + i * 8, v)
            buf.putFloat(prefixBytes + i * 8 + 4, -v * 0.5f)
        }
        val expected = ByteArray(buf.capacity())
        buf.duplicate().apply { clear(); get(expected) }

        stage.process(buf, 2, 48000)

        assertThat(buf.position()).isEqualTo(prefixBytes)
        val actual = ByteArray(buf.capacity())
        buf.duplicate().apply { clear(); get(actual) }
        assertThat(actual).isEqualTo(expected)
    }

    @Test
    fun classicOrbitHasZeroDeadQuadrantAndAlternatesEarsSmoothly() {
        val sr = 48000
        val stage = SpatializationStage().apply {
            mode = SpatializationMode.D8
            path = SpatialPath.CLASSIC
            speedScale = 2.0f // ~4.35s full circle
            intensity = 1f
            roomSpace = 0.0f // pure direct binaural panning for clear L/R envelope measurement
        }

        val totalSeconds = 6
        val totalFrames = sr * totalSeconds
        val buf = allocateStereoFloatBuffer(totalFrames)
        writeStereoTone(buf, totalFrames, sr, 1200.0)
        stage.process(buf, 2, sr)

        // Check 120ms windows across full 6s rotation: must reach strong Left-loud AND strong Right-loud,
        // and never remain deadlocked in an equal-level quadrant for half a cycle.
        val winFrames = sr / 8 // 125ms
        val diffs = mutableListOf<Double>()
        var leftDominantCount = 0
        var rightDominantCount = 0
        var start = sr / 4 // skip initial 250ms ramp-in
        while (start + winFrames < totalFrames) {
            val (rmsL, rmsR) = rmsRange(buf, start, start + winFrames)
            assertThat(rmsL).isFinite()
            assertThat(rmsR).isFinite()
            val ratio = rmsL / (rmsR + 1e-9)
            diffs += ratio
            if (ratio > 1.35) leftDominantCount++
            if (ratio < 1.0 / 1.35) rightDominantCount++
            start += winFrames
        }

        assertThat(leftDominantCount).isGreaterThan(6)
        assertThat(rightDominantCount).isGreaterThan(6)
        // Must sweep smoothly without multi-window frozen floor lock.
        val maxStretchNearUnity = diffs.fold(0 to 0) { (best, cur), r ->
            if (abs(r - 1.0) < 0.08) maxOf(best, cur + 1) to (cur + 1) else best to 0
        }.first
        assertThat(maxStretchNearUnity).isLessThan(5)
    }

    @Test
    fun contralateralEarReceivesWoodworthItdLagAndHeadShadowLowpass() {
        val sr = 48000
        val stage = SpatializationStage().apply {
            mode = SpatializationMode.D8
            path = SpatialPath.CLASSIC
            speedScale = 2.2f
            intensity = 1f
            roomSpace = 0.0f
        }

        // Advance phase cleanly to hard-right azimuth (~pi/2): 0.115 * 2.2 = 0.253 Hz -> 1/4 cycle ~ 0.988s
        val warmupFrames = (sr * 0.99f).toInt()
        val warmBuf = allocateStereoFloatBuffer(warmupFrames)
        writeStereoTone(warmBuf, warmupFrames, sr, 5000.0, ampL = 0.4f, ampR = 0.4f)
        stage.process(warmBuf, 2, sr)

        // Probe burst right at hard-right (~pi/2): Right ear is near (bright/early), Left ear is far (darker/lagging).
        val probeFrames = 512
        val impulseStart = 64
        val probe = allocateStereoFloatBuffer(probeFrames)
        for (i in impulseStart until impulseStart + 12) {
            val env = sin(PI * (i - impulseStart) / 11.0).toFloat()
            // Broad-band positive transient burst on both channels
            probe.putFloat(i * 8, 0.7f * env)
            probe.putFloat(i * 8 + 4, 0.7f * env)
        }
        stage.process(probe, 2, sr)

        var peakRIdx = 0
        var peakRVal = 0f
        var peakLIdx = 0
        var peakLVal = 0f
        for (i in 0 until probeFrames) {
            val l = abs(probe.getFloat(i * 8))
            val r = abs(probe.getFloat(i * 8 + 4))
            if (r > peakRVal) {
                peakRVal = r
                peakRIdx = i
            }
            if (l > peakLVal) {
                peakLVal = l
                peakLIdx = i
            }
        }

        // Near ear (Right) louder than far ear (Left), and far ear delayed by ~22..34 samples (Woodworth ~0.65ms @ 48k)
        assertThat(peakRVal).isGreaterThan(peakLVal * 2.0f)
        assertThat(peakLIdx - peakRIdx).isAtLeast(16)
        assertThat(peakLIdx - peakRIdx).isAtMost(40)
    }

    @Test
    fun roomSpaceControlsStereoDecorrelatedReverbTail() {
        val sr = 48000

        fun measureReverbTail(space: Float, mode: SpatializationMode): Pair<Double, Double> {
            val stage = SpatializationStage().apply {
                this.mode = mode
                path = SpatialPath.CLASSIC
                speedScale = 1f
                intensity = 1f
                roomSpace = space
            }
            // Ramp on gently for 0.1s then send stereo noise burst for 0.15s followed by 0.6s silence.
            val total = (sr * 0.85f).toInt()
            val buf = allocateStereoFloatBuffer(total)
            for (i in (sr * 0.10f).toInt() until (sr * 0.25f).toInt()) {
                val s = (sin(2.0 * PI * 920.0 * i / sr) * 0.5 + sin(2.0 * PI * 2130.0 * i / sr) * 0.35).toFloat()
                buf.putFloat(i * 8, s)
                buf.putFloat(i * 8 + 4, s * 0.7f)
            }
            stage.process(buf, 2, sr)
            val tailStart = (sr * 0.28f).toInt()
            val tailEnd = (sr * 0.78f).toInt()
            val (tailL, tailR) = rmsRange(buf, tailStart, tailEnd)
            // Compute L/R correlation in tail to verify genuine stereo decorrelation.
            var dot = 0.0
            var eL = 0.0
            var eR = 0.0
            for (i in tailStart until tailEnd) {
                val l = buf.getFloat(i * 8).toDouble()
                val r = buf.getFloat(i * 8 + 4).toDouble()
                dot += l * r
                eL += l * l
                eR += r * r
            }
            val corr = dot / (sqrt(eL * eR) + 1e-12)
            return ((tailL + tailR) * 0.5) to corr
        }

        val (dryTail, _) = measureReverbTail(0.0f, SpatializationMode.D8)
        val (midTail, midCorr) = measureReverbTail(0.65f, SpatializationMode.D8)
        val (hallTail, hallCorr) = measureReverbTail(1.0f, SpatializationMode.D8)
        val (hall16Tail, hall16Corr) = measureReverbTail(0.85f, SpatializationMode.D16)

        assertThat(dryTail).isLessThan(0.002)
        assertThat(midTail).isGreaterThan(dryTail * 5.0)
        assertThat(hallTail).isGreaterThan(midTail * 1.25)
        assertThat(abs(midCorr)).isLessThan(0.85)
        assertThat(abs(hallCorr)).isLessThan(0.85)
        assertThat(hall16Tail).isGreaterThan(0.005)
        assertThat(abs(hall16Corr)).isLessThan(0.85)
    }

    @Test
    fun mode16dDiffersSubstantiallyFrom8dAcrossAllThreePaths() {
        val sr = 48000
        val frames = sr * 3

        for (p in SpatialPath.entries) {
            fun runMode(m: SpatializationMode): ByteBuffer {
                val stage = SpatializationStage().apply {
                    mode = m
                    path = p
                    speedScale = 1.4f
                    intensity = 1f
                    roomSpace = 0.65f
                }
                val buf = allocateStereoFloatBuffer(frames)
                for (i in 0 until frames) {
                    val t = i.toDouble() / sr
                    // Layered mix: centered low/vocal core (550 Hz) + wide stereo synth (3400 Hz)
                    val core = sin(2.0 * PI * 550.0 * t).toFloat() * 0.35f
                    val stereo = sin(2.0 * PI * 3400.0 * t).toFloat() * 0.25f
                    buf.putFloat(i * 8, core + stereo)
                    buf.putFloat(i * 8 + 4, core - stereo)
                }
                stage.process(buf, 2, sr)
                return buf
            }

            val out8 = runMode(SpatializationMode.D8)
            val out16 = runMode(SpatializationMode.D16)

            var diffEnergy = 0.0
            var refEnergy = 0.0
            for (i in (sr / 2) until frames) {
                val dL = (out8.getFloat(i * 8) - out16.getFloat(i * 8)).toDouble()
                val dR = (out8.getFloat(i * 8 + 4) - out16.getFloat(i * 8 + 4)).toDouble()
                val rL = out8.getFloat(i * 8).toDouble()
                val rR = out8.getFloat(i * 8 + 4).toDouble()
                diffEnergy += dL * dL + dR * dR
                refEnergy += rL * rL + rR * rR
            }
            val relDiff = sqrt(diffEnergy / (refEnergy + 1e-12))
            assertThat(relDiff).isGreaterThan(0.20)
        }
    }

    @Test
    fun subBassStaysAnchoredMoreTightlyThanMidHighFrequencies() {
        val sr = 48000
        fun maxLrImbalanceRatio(freqHz: Double): Double {
            val stage = SpatializationStage().apply {
                mode = SpatializationMode.D8
                path = SpatialPath.CLASSIC
                speedScale = 2.0f
                intensity = 1f
                roomSpace = 0.0f
            }
            val frames = sr * 4
            val buf = allocateStereoFloatBuffer(frames)
            writeStereoTone(buf, frames, sr, freqHz)
            stage.process(buf, 2, sr)
            var maxImbalance = 1.0
            var pos = sr / 4
            while (pos + sr / 8 < frames) {
                val (l, r) = rmsRange(buf, pos, pos + sr / 8)
                val ratio = maxOf(l, r) / (minOf(l, r) + 1e-9)
                if (ratio > maxImbalance) maxImbalance = ratio
                pos += sr / 8
            }
            return maxImbalance
        }

        val bassSwing = maxLrImbalanceRatio(55.0)
        val vocalSwing = maxLrImbalanceRatio(1800.0)
        assertThat(bassSwing).isLessThan(vocalSwing * 0.55)
    }

    @Test
    fun multiSampleRateAndResetKeepSignalFiniteBoundedAndClean() {
        for (sr in intArrayOf(44100, 48000, 96000, 192000)) {
            val stage = SpatializationStage().apply {
                mode = SpatializationMode.D16
                path = SpatialPath.ORBIT
                speedScale = 1.3f
                intensity = 1f
                roomSpace = 0.75f
            }
            val frames = sr / 2
            val buf = allocateStereoFloatBuffer(frames, direct = (sr == 96000))
            writeStereoTone(buf, frames, sr, 440.0, 880.0, 0.5f, 0.5f)
            stage.process(buf, 2, sr)

            for (i in 0 until frames) {
                val l = buf.getFloat(i * 8)
                val r = buf.getFloat(i * 8 + 4)
                assertThat(l).isFinite()
                assertThat(r).isFinite()
                assertThat(abs(l)).isAtMost(1.0f)
                assertThat(abs(r)).isAtMost(1.0f)
            }

            // Reset wipes reverb tails cleanly.
            stage.reset()
            val silence = allocateStereoFloatBuffer(2048)
            stage.process(silence, 2, sr)
            val (tailL, tailR) = rmsRange(silence, 0, 2048)
            assertThat(tailL).isLessThan(1e-6)
            assertThat(tailR).isLessThan(1e-6)
        }
    }

    @Test
    fun centeredMidVocalsHaveZeroCombNotchesAndClearPresence() {
        val sr = 48000
        val vocalBandHz = doubleArrayOf(260.0, 520.0, 1000.0, 1800.0, 2650.0, 3400.0)
        for (mode in arrayOf(SpatializationMode.D8, SpatializationMode.D16)) {
            val energies = vocalBandHz.map { fHz ->
                val stage = SpatializationStage().apply {
                    this.mode = mode
                    path = SpatialPath.CLASSIC
                    speedScale = 0.4f
                    intensity = 1f
                    roomSpace = 0.35f
                    vocalFocus = 0.65f
                }
                val frames = sr / 4
                val buf = allocateStereoFloatBuffer(frames)
                writeStereoTone(buf, frames, sr, fHz, fHz, ampL = 0.35f, ampR = 0.35f)
                stage.process(buf, 2, sr)
                val (l, r) = rmsRange(buf, frames / 3, frames)
                (l + r) * 0.5
            }
            val minRms = energies.min()
            val maxRms = energies.max()
            // Every vocal formant remains strong (>= 0.28 rms for 0.35 input) with no comb-filter dip.
            assertThat(minRms).isGreaterThan(0.28)
            assertThat(maxRms / minRms).isLessThan(2.0)
        }
    }

    @Test
    fun vocalFocusBoostsPresenceOverNaturalSettingWithoutClipping() {
        val sr = 48000
        fun measureVocalBandRatio(focus: Float): Double {
            val stage = SpatializationStage().apply {
                mode = SpatializationMode.D8
                path = SpatialPath.CLASSIC
                speedScale = 1f
                intensity = 1f
                roomSpace = 0.5f
                vocalFocus = focus
            }
            val frames = sr
            val buf = allocateStereoFloatBuffer(frames)
            writeStereoTone(buf, frames, sr, 2400.0, 2400.0, ampL = 0.32f, ampR = 0.32f)
            stage.process(buf, 2, sr)
            val (l, r) = rmsRange(buf, sr / 4, frames)
            return (l + r) * 0.5
        }

        val natural = measureVocalBandRatio(0.0f)
        val focused = measureVocalBandRatio(1.0f)
        assertThat(focused).isGreaterThan(natural * 1.25)
    }

    @Test
    fun beatSyncModulatesOrbitPhaseUnderBeatPulses() {
        val sr = 48000
        val frames = sr * 2
        fun renderWithBeatSync(sync: Boolean): ByteBuffer {
            val stage = SpatializationStage().apply {
                mode = SpatializationMode.D8
                path = SpatialPath.CLASSIC
                speedScale = 1.5f
                intensity = 1f
                roomSpace = 0.0f
                beatSync = sync
            }
            val buf = allocateStereoFloatBuffer(frames)
            for (i in 0 until frames) {
                val t = i.toDouble() / sr
                val inKick = (i % (sr / 4)) < (sr / 18)
                val kick = if (inKick) sin(2.0 * PI * 55.0 * t).toFloat() * 0.65f else 0f
                val lead = sin(2.0 * PI * 1400.0 * t).toFloat() * 0.35f
                buf.putFloat(i * 8, kick + lead)
                buf.putFloat(i * 8 + 4, kick + lead)
            }
            stage.process(buf, 2, sr)
            return buf
        }

        val plain = renderWithBeatSync(false)
        val synced = renderWithBeatSync(true)
        var diffSq = 0.0
        for (i in (sr / 2) until frames) {
            val dl = (synced.getFloat(i * 8) - plain.getFloat(i * 8)).toDouble()
            val dr = (synced.getFloat(i * 8 + 4) - plain.getFloat(i * 8 + 4)).toDouble()
            diffSq += dl * dl + dr * dr
        }
        assertThat(sqrt(diffSq / (frames * 3 / 2))).isGreaterThan(0.012)
    }

    @Test
    fun hot808BeatSyncPlaybackRemainsBoundedAndFreeOfHarshWaveshaping() {
        val sr = 48_000
        val frames = sr * 2
        val stage = SpatializationStage().apply {
            mode = SpatializationMode.D8
            path = SpatialPath.CLASSIC
            speedScale = 1f
            intensity = 1f
            roomSpace = 0.5f
            vocalFocus = 0.65f
            beatSync = true
        }
        val buf = allocateStereoFloatBuffer(frames)
        for (i in 0 until frames) {
            val t = i.toDouble() / sr
            val subBass = 0.78 * sin(2.0 * PI * 55.0 * t)
            val synthLead = 0.22 * sin(2.0 * PI * 2800.0 * t)
            val sample = (subBass + synthLead).toFloat()
            buf.putFloat(i * 8, sample)
            buf.putFloat(i * 8 + 4, sample)
        }
        stage.process(buf, 2, sr)

        var maxPeak = 0f
        // Check Goertzel sideband at 2800 +/- 110 Hz (which stateless tanh 55Hz waveshaping excites heavily).
        val winStart = sr
        val winLen = sr / 2
        var cosIm = 0.0
        var sinIm = 0.0
        var cosLead = 0.0
        var sinLead = 0.0
        val wIm = 2.0 * PI * 2910.0 / sr
        val wLead = 2.0 * PI * 2800.0 / sr
        for (i in 0 until frames) {
            val l = buf.getFloat(i * 8)
            val r = buf.getFloat(i * 8 + 4)
            assertThat(l).isFinite()
            assertThat(r).isFinite()
            maxPeak = maxOf(maxPeak, abs(l), abs(r))
            if (i in winStart until winStart + winLen) {
                val n = i - winStart
                val mono = (l + r) * 0.5
                cosIm += mono * kotlin.math.cos(wIm * n)
                sinIm += mono * kotlin.math.sin(wIm * n)
                cosLead += mono * kotlin.math.cos(wLead * n)
                sinLead += mono * kotlin.math.sin(wLead * n)
            }
        }
        val imAmp = (2.0 / winLen) * sqrt(cosIm * cosIm + sinIm * sinIm)
        val leadAmp = (2.0 / winLen) * sqrt(cosLead * cosLead + sinLead * sinLead)
        assertThat(maxPeak).isAtMost(1.0f)
        // IM chop sideband stays minimal relative to the 2.8 kHz lead (< 2%).
        assertThat(imAmp / (leadAmp + 1e-6)).isLessThan(0.02)
    }
}

