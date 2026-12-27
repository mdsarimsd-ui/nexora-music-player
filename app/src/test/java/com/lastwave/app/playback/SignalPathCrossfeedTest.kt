package com.lastwave.app.playback

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SignalPathCrossfeedTest {

    private fun baseInput(
        dspBypassEnabled: Boolean = false,
        spatialMode: SpatializationMode = SpatializationMode.OFF,
        crossfeedMode: Int = 0,
    ) = SignalPathInput(
        sourceLabel = "FLAC 24/96",
        sourceRateHz = 96000,
        sourceBitDepth = 24,
        isLossless = true,
        appOutputRateHz = 96000,
        platformMixerRateHz = 48000,
        dspBypassEnabled = dspBypassEnabled,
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
        glitchCount = 0L,
        isPlaying = true,
        spatialMode = spatialMode,
        crossfeedMode = crossfeedMode,
    )

    @Test
    fun dspSummaryDisplaysActiveCrossfeedOnlyWhenSpatializerAndBypassAreOff() {
        val studioCrossfeed = evaluateSignalPath(baseInput(crossfeedMode = 2))
        assertThat(studioCrossfeed.dspSummary).contains("Studio BS2B")

        val suppressedBy8d = evaluateSignalPath(
            baseInput(spatialMode = SpatializationMode.D8, crossfeedMode = 2),
        )
        assertThat(suppressedBy8d.dspSummary).contains("8D Binaural")
        assertThat(suppressedBy8d.dspSummary).doesNotContain("BS2B")

        val suppressedByBypass = evaluateSignalPath(
            baseInput(dspBypassEnabled = true, crossfeedMode = 2),
        )
        assertThat(suppressedByBypass.dspSummary).contains("No DSP")
    }
}
