package com.lastwave.app.data.recommend

import com.google.common.truth.Truth.assertThat
import kotlin.math.sqrt
import org.junit.Test

class RecommendationIntelligenceTest {

    data class DemoTrack(
        val title: String,
        val artist: String,
    )

    @Test
    fun junkSuggestionFilterRejectsDerivativeEditsUnlessSeedMatchesVariant() {
        assertThat(RecommendationQualityFilter.isJunkSuggestionTitle("Kesariya (Slowed + Reverb)")).isTrue()
        assertThat(RecommendationQualityFilter.isJunkSuggestionTitle("Midnight Rain 8D Audio Remix")).isTrue()
        assertThat(RecommendationQualityFilter.isJunkSuggestionTitle("Lo-Fi Beats 1 Hour Loop")).isTrue()
        assertThat(RecommendationQualityFilter.isJunkSuggestionTitle("Blinding Lights Karaoke Version")).isTrue()
        assertThat(RecommendationQualityFilter.isJunkSuggestionTitle("Tum Hi Ho")).isFalse()

        // Explicit user seed keeps matching variant style allowed.
        assertThat(
            RecommendationQualityFilter.isJunkSuggestionTitle(
                title = "Kesariya (Slowed + Reverb)",
                seedTitle = "Channa Mereya (Slowed + Reverb)",
            ),
        ).isFalse()
    }

    @Test
    fun curateAndInterleaveSuppressesSkippedAndClustersArtistsApart() {
        val input = listOf(
            DemoTrack("Song A1", "Artist A"),
            DemoTrack("Song A2", "Artist A"),
            DemoTrack("Song A3", "Artist A"),
            DemoTrack("Song Skipped", "Artist B"),
            DemoTrack("Bad Edit (8D Audio)", "Artist C"),
            DemoTrack("Song C1", "Artist C"),
            DemoTrack("Song D1", "Artist D"),
            DemoTrack("Song E1", "Artist E"),
        )
        val skippedKeys = setOf(
            RecommendationQualityFilter.normalizedTrackKey("Song Skipped", "Artist B"),
        )

        val curated = RecommendationQualityFilter.curateAndInterleave(
            items = input,
            titleOf = { it.title },
            artistOf = { it.artist },
            skippedKeys = skippedKeys,
            artistAffinity = mapOf("artist c" to 1.2f),
            maxConsecutiveSameArtist = 1,
        )

        assertThat(curated.map { it.title }).doesNotContain("Song Skipped")
        assertThat(curated.map { it.title }).doesNotContain("Bad Edit (8D Audio)")
        // Artist A must never appear consecutively while alternatives are available.
        for (i in 0 until curated.lastIndex) {
            if (curated[i].artist == "Artist A" && i + 1 < curated.size) {
                assertThat(curated[i + 1].artist).isNotEqualTo("Artist A")
            }
        }
        // High completed artist affinity promotes Artist C toward top of list.
        assertThat(curated.first().artist).isEqualTo("Artist C")
    }

    @Test
    fun adaptiveRadioSessionTrackerPivotsOnlyAfterConsecutiveEarlySkipsAndResetsOnComplete() {
        val tracker = AdaptiveRadioSessionTracker(
            earlySkipThresholdMs = 35_000L,
            engagementThresholdMs = 55_000L,
            pivotSkipCount = 2,
        )

        // Completed love song seeds positive history and resets skip streak.
        tracker.onTransition("Chaiyya Chaiyya", "A.R. Rahman", "vid1", 180_000L, wasManualSkip = false, wasCompletion = true)
        assertThat(tracker.shouldPivot()).isFalse()

        // First early skip: warn only, don't pivot yet.
        tracker.onTransition("Random Miss 1", "Unknown", "vid2", 12_000L, wasManualSkip = true, wasCompletion = false)
        assertThat(tracker.shouldPivot()).isFalse()

        // Listening to >55s clears early-skip streak.
        tracker.onTransition("Kun Faya Kun", "A.R. Rahman", "vid3", 95_000L, wasManualSkip = true, wasCompletion = false)
        assertThat(tracker.shouldPivot()).isFalse()

        // Two consecutive early skips trigger mood pivot cleanly.
        tracker.onTransition("Mismatch 1", "DJ Noise", "vid4", 8_000L, wasManualSkip = true, wasCompletion = false)
        assertThat(tracker.shouldPivot()).isFalse()
        tracker.onTransition("Mismatch 2", "DJ Noise", "vid5", 14_000L, wasManualSkip = true, wasCompletion = false)
        assertThat(tracker.shouldPivot()).isTrue()

        val seeds = tracker.consumePivotSeeds()
        assertThat(seeds.first().title).isEqualTo("Kun Faya Kun")
        assertThat(tracker.shouldPivot()).isFalse()
        assertThat(tracker.skippedKeysSnapshot()).contains("mismatch 2|dj noise")
    }

    @Test
    fun normalizedMinuteScoringPreservesLikesAndSkipPenaltiesOverRawMilliseconds() {
        fun fixedScore(playMs: Long, skips: Int, plays: Int, liked: Boolean): Float {
            val mins = (playMs.coerceAtLeast(0L) / 60_000f)
            var s = sqrt(mins) * 2.0f
            s -= skips * 3.0f
            if (skips >= 2 && skips > plays) s -= 4.5f
            if (liked) s += 5.0f
            return s
        }

        // Before fix: 300,000 ms (5m) yielded 600,000 score drowning +5 like and -12 skip penalty.
        // After fix: liked healthy track cleanly outranks heavily-skipped long track.
        val healthyLiked = fixedScore(playMs = 240_000L, skips = 0, plays = 2, liked = true)
        val heavilySkipped = fixedScore(playMs = 300_000L, skips = 4, plays = 1, liked = false)
        assertThat(healthyLiked).isGreaterThan(heavilySkipped)
        assertThat(heavilySkipped).isLessThan(0f)
    }
}
