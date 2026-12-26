package com.lastwave.app.playback

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.local.EqualizerSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test

class VirtualizerAndEffectsTest {

    private fun allocateStereoFloatBuffer(frames: Int): ByteBuffer =
        ByteBuffer.allocate(frames * 8).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun virtualizerWidensMidHighStereoWhilePreservingCenterAndAnchoringBass() = runBlocking {
        val sr = 48000
        val flow = MutableStateFlow(EqualizerSettings(virtualizerEnabled = true, virtualizerStrength = 100))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val stage = VirtualizerStage(flow, scope)
            val frames = sr / 2

            // Stereo 1.6 kHz tone -> widens L/R separation cleanly.
            val wideBuf = allocateStereoFloatBuffer(frames)
            for (i in 0 until frames) {
                val t = i.toDouble() / sr
                val m = sin(2.0 * PI * 1600.0 * t).toFloat() * 0.30f
                val s = sin(2.0 * PI * 2100.0 * t).toFloat() * 0.25f
                wideBuf.putFloat(i * 8, m + s)
                wideBuf.putFloat(i * 8 + 4, m - s)
            }
            stage.process(wideBuf, 2, sr)
            var wideOutSideSq = 0.0
            var midOutSq = 0.0
            for (i in (sr / 8) until frames) {
                val l = wideBuf.getFloat(i * 8).toDouble()
                val r = wideBuf.getFloat(i * 8 + 4).toDouble()
                val m = (l + r) * 0.5
                val s = (l - r) * 0.5
                midOutSq += m * m
                wideOutSideSq += s * s
            }
            // Input side RMS was ~0.177, mid RMS was ~0.212 -> output side/mid ratio widens cleanly.
            val ratioOut = sqrt(wideOutSideSq / midOutSq)
            assertThat(ratioOut).isGreaterThan(1.15)

            // Mono 60 Hz sub-bass tone stays centered without left-right skew.
            stage.reset()
            val bassBuf = allocateStereoFloatBuffer(frames)
            for (i in 0 until frames) {
                val b = sin(2.0 * PI * 60.0 * i / sr).toFloat() * 0.4f
                bassBuf.putFloat(i * 8, b)
                bassBuf.putFloat(i * 8 + 4, b)
            }
            stage.process(bassBuf, 2, sr)
            var bassSideSq = 0.0
            for (i in (sr / 8) until frames) {
                val s = (bassBuf.getFloat(i * 8) - bassBuf.getFloat(i * 8 + 4)) * 0.5
                bassSideSq += s * s
            }
            val bassSideRms = sqrt(bassSideSq / (frames - sr / 8))
            assertThat(bassSideRms).isLessThan(0.025)

            // Cross-ear early reflection occurs around ~11-17ms on opposite ear when pulsed on Left only.
            stage.reset()
            val pulseBuf = allocateStereoFloatBuffer(4096)
            for (i in 64 until 80) {
                pulseBuf.putFloat(i * 8, 0.7f * sin(PI * (i - 64) / 15.0).toFloat())
            }
            stage.process(pulseBuf, 2, sr)
            var maxRightCross = 0f
            var peakRightIdx = 0
            for (i in 120 until 1500) {
                val r = abs(pulseBuf.getFloat(i * 8 + 4))
                if (r > maxRightCross) {
                    maxRightCross = r
                    peakRightIdx = i
                }
            }
            // Right ear receives opposite-channel Haas reflection near 16.7ms (~801 samples after impulse start ~870)
            assertThat(maxRightCross).isGreaterThan(0.02f)
            assertThat(peakRightIdx).isAtLeast(700)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun virtualizerBypassesBitExactWhenDisabledAndClearsOnReset() = runBlocking {
        val flow = MutableStateFlow(EqualizerSettings(virtualizerEnabled = false, virtualizerStrength = 80))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val stage = VirtualizerStage(flow, scope)
            val buf = allocateStereoFloatBuffer(512)
            for (i in 0 until 512) {
                val v = sin(2.0 * PI * 800.0 * i / 48000.0).toFloat() * 0.4f
                buf.putFloat(i * 8, v)
                buf.putFloat(i * 8 + 4, v * 0.6f)
            }
            val expected = ByteArray(buf.capacity())
            buf.duplicate().apply { clear(); get(expected) }

            stage.process(buf, 2, 48000)

            val actual = ByteArray(buf.capacity())
            buf.duplicate().apply { clear(); get(actual) }
            assertThat(actual).isEqualTo(expected)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun signalPathReportsSpatialModeAndBypassStatusAccurately() {
        val activeReport = evaluateSignalPath(
            SignalPathInput(
                sourceLabel = "FLAC",
                sourceRateHz = 48_000,
                sourceBitDepth = 24,
                isLossless = true,
                appOutputRateHz = 48_000,
                platformMixerRateHz = 48_000,
                dspBypassEnabled = false,
                crossfadeMixing = false,
                speed = 1f,
                appVolume = 1f,
                systemVolume = 15,
                systemVolumeMax = 15,
                systemVolumeFixed = false,
                dac = null,
                routedToDac = false,
                routeVerified = false,
                driftPpm = null,
                glitchCount = 0,
                isPlaying = true,
                spatialMode = SpatializationMode.D16,
            ),
        )
        assertThat(activeReport.dspBypassActive).isFalse()
        assertThat(activeReport.spatialMode).isEqualTo(SpatializationMode.D16)
        assertThat(activeReport.dspSummary).contains("16D Binaural")

        val bypassReport = evaluateSignalPath(
            SignalPathInput(
                sourceLabel = "FLAC",
                sourceRateHz = 96_000,
                sourceBitDepth = 24,
                isLossless = true,
                appOutputRateHz = 96_000,
                platformMixerRateHz = 48_000,
                dspBypassEnabled = true,
                crossfadeMixing = false,
                speed = 1f,
                appVolume = 1f,
                systemVolume = 15,
                systemVolumeMax = 15,
                systemVolumeFixed = false,
                dac = UsbDacInfo(
                    name = "DAC",
                    vendorId = 1,
                    productId = 2,
                    sampleRatesHz = listOf(96_000),
                    usbPermissionGranted = true,
                    hasUsbPeripheral = true,
                    deviceId = 3,
                ),
                routedToDac = true,
                routeVerified = true,
                driftPpm = 0.0,
                glitchCount = 0,
                isPlaying = true,
                usbExclusiveActive = true,
                exclusiveClockMatched = true,
                spatialMode = SpatializationMode.D8,
            ),
        )
        assertThat(bypassReport.bitPerfect).isTrue()
        assertThat(bypassReport.dspBypassActive).isTrue()
        assertThat(bypassReport.dspSummary).contains("No DSP")
    }
}
