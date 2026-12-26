package com.lastwave.app.data.taste

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.local.db.SongPlayStatsEntity
import com.lastwave.app.data.repository.SongPlayStatsRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Test

class ForYouRepositoryTest {

    private fun entry(
        title: String,
        artist: String,
        playCount: Int,
        totalPlayTimeMs: Long,
        skipCount: Int = 0,
        lastPlayedAtMillis: Long = System.currentTimeMillis(),
        videoId: String? = null,
    ) = SongPlayStatsEntity(
        trackKey = "$title|$artist".lowercase(),
        title = title,
        artist = artist,
        artworkUrl = null,
        videoId = videoId,
        playCount = playCount,
        skipCount = skipCount,
        totalPlayTimeMs = totalPlayTimeMs,
        lastPlayedAtMillis = lastPlayedAtMillis,
    )

    @Test
    fun `skips tracks skipped on a third or more of plays while keeping boundary below`() = runBlocking {
        val now = System.currentTimeMillis()
        val fiveDaysAgo = now - 5 * 86_400_000L
        val statsRepo = mockk<SongPlayStatsRepository>()
        coEvery { statsRepo.mostPlayedSince(days = 365, limit = 400) } returns listOf(
            // skipCount < 3 -> kept even if skipCount * 3 >= playCount
            entry("Low Skip Count", "Artist A", playCount = 2, totalPlayTimeMs = 180_000L, skipCount = 2, lastPlayedAtMillis = fiveDaysAgo),
            // skipCount == 3, playCount == 9 -> 3 * 3 >= 9 -> excluded
            entry("Skipped One Third", "Artist B", playCount = 9, totalPlayTimeMs = 1_800_000L, skipCount = 3, lastPlayedAtMillis = fiveDaysAgo),
            // skipCount == 3, playCount == 10 -> 3 * 3 < 10 -> kept
            entry("Kept Above Threshold", "Artist C", playCount = 10, totalPlayTimeMs = 1_800_000L, skipCount = 3, lastPlayedAtMillis = fiveDaysAgo),
        )
        coEvery { statsRepo.recentlyPlayed(limit = 80) } returns emptyList()

        val result = ForYouRepository(statsRepo).forYou()

        assertThat(result.map { it.name }).containsExactly("Kept Above Threshold", "Low Skip Count").inOrder()
    }

    @Test
    fun `rediscovery curve boosts 2 to 45 day idle over yesterday and long forgotten`() = runBlocking {
        val now = System.currentTimeMillis()
        val statsRepo = mockk<SongPlayStatsRepository>()
        // Equal core score (playCount=10, 10min listened) across all 4 rediscovery buckets:
        // <2d -> 0.72x, 2..45d -> 1.35x, 46..120d -> 1.00x, >120d -> 0.82x
        coEvery { statsRepo.mostPlayedSince(days = 365, limit = 400) } returns listOf(
            entry("Yesterday", "Artist", playCount = 10, totalPlayTimeMs = 600_000L, lastPlayedAtMillis = now - 12 * 3_600_000L),
            entry("Sweet Spot", "Artist", playCount = 10, totalPlayTimeMs = 600_000L, lastPlayedAtMillis = now - 10 * 86_400_000L),
            entry("Medium Old", "Artist", playCount = 10, totalPlayTimeMs = 600_000L, lastPlayedAtMillis = now - 60 * 86_400_000L),
            entry("Long Forgotten", "Artist", playCount = 10, totalPlayTimeMs = 600_000L, lastPlayedAtMillis = now - 200 * 86_400_000L),
        )
        coEvery { statsRepo.recentlyPlayed(limit = 80) } returns emptyList()

        val result = ForYouRepository(statsRepo).forYou()

        assertThat(result.map { it.name }).containsExactly(
            "Sweet Spot",
            "Medium Old",
            "Long Forgotten",
            "Yesterday",
        ).inOrder()
    }

    @Test
    fun `filters blanks podcasts barely heard and enforces limit`() = runBlocking {
        val now = System.currentTimeMillis() - 5 * 86_400_000L
        val statsRepo = mockk<SongPlayStatsRepository>()
        coEvery { statsRepo.mostPlayedSince(days = 365, limit = 400) } returns listOf(
            entry("", "Artist", playCount = 20, totalPlayTimeMs = 600_000L, lastPlayedAtMillis = now),
            entry("Song", "", playCount = 20, totalPlayTimeMs = 600_000L, lastPlayedAtMillis = now),
            entry("Episode 1", "Podcast", playCount = 20, totalPlayTimeMs = 600_000L, lastPlayedAtMillis = now),
            entry("Barely Heard", "Artist", playCount = 0, totalPlayTimeMs = 59_999L, lastPlayedAtMillis = now),
            // 60s of listening with 0 playCount still has taste signal (not filtered)
            entry("Long Partial Listen", "Artist", playCount = 0, totalPlayTimeMs = 60_000L, lastPlayedAtMillis = now),
            entry("Top Track", "Artist", playCount = 4, totalPlayTimeMs = 3_600_000L, lastPlayedAtMillis = now, videoId = "vid123"),
        )
        coEvery { statsRepo.recentlyPlayed(limit = 80) } returns listOf(
            entry("Recent Only", "Artist", playCount = 1, totalPlayTimeMs = 120_000L, lastPlayedAtMillis = now),
        )

        val result = ForYouRepository(statsRepo).forYou(limit = 2)

        assertThat(result).hasSize(2)
        assertThat(result[0].name).isEqualTo("Top Track")
        assertThat(result[0].videoId).isEqualTo("vid123")
        assertThat(result[1].name).isEqualTo("Recent Only")
    }

    @Test
    fun `divides play time inside sqrt so long listened minutes outweigh extra short plays`() = runBlocking {
        val now = System.currentTimeMillis()
        val sameBucket = now - 10 * 86_400_000L
        val statsRepo = mockk<SongPlayStatsRepository>()
        // With sqrt(ms / 60_000f): 60m + 1*1.5 = 7.746 + 1.5 = 9.246
        // 1m + 3*1.5 = 1.0 + 4.5 = 5.5 -> Deep Listen MUST rank ahead of Short Plays.
        // Under the old sqrt(ms) / 60_000f bug, Deep Listen scored 0.032 + 1.5 = 1.532 and lost to 4.504.
        coEvery { statsRepo.mostPlayedSince(days = 365, limit = 400) } returns listOf(
            entry("Short Plays", "Artist", playCount = 3, totalPlayTimeMs = 60_000L, lastPlayedAtMillis = sameBucket),
            entry("Deep Listen", "Artist", playCount = 1, totalPlayTimeMs = 3_600_000L, lastPlayedAtMillis = sameBucket),
        )
        coEvery { statsRepo.recentlyPlayed(limit = 80) } returns emptyList()

        val result = ForYouRepository(statsRepo).forYou()

        assertThat(result.map { it.name }).containsExactly("Deep Listen", "Short Plays").inOrder()
    }
}
