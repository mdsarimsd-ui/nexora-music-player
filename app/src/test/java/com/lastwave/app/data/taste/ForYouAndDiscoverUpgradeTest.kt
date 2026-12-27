package com.lastwave.app.data.taste

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.discover.DiscoverRepository
import com.lastwave.app.data.generate.GenerateRepository
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.TasteProfile
import com.lastwave.app.data.generate.TasteProfileProvider
import com.lastwave.app.data.local.db.SongPlayStatsEntity
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.recommend.RecommendationRepository
import com.lastwave.app.data.repository.SongPlayStatsRepository
import com.lastwave.app.data.ytmusic.YtConnection
import com.lastwave.app.data.ytmusic.YtMusicAuthManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ForYouAndDiscoverUpgradeTest {

    @Test
    fun forYou_scoresMinutesProperlySuppressesJunkDedupesCanonicalAndInterleavesArtists() = runTest {
        val now = System.currentTimeMillis()
        val fiveDaysAgo = now - 5L * 86_400_000L

        val stats = listOf(
            // 900 minutes -> sqrt(900) = 30.0 + 3.0 = 33.0 (previously broken sqrt(ms)/60_000 = 0.12)
            SongPlayStatsEntity(
                trackKey = "deep favorite|artist one",
                title = "Deep Favorite",
                artist = "Artist One",
                videoId = "vid1",
                totalPlayTimeMs = 900L * 60_000L,
                playCount = 2,
                skipCount = 0,
                lastPlayedAtMillis = fiveDaysAgo,
            ),
            SongPlayStatsEntity(
                trackKey = "second by artist|artist one",
                title = "Second By Artist",
                artist = "Artist One",
                videoId = "vid2",
                totalPlayTimeMs = 400L * 60_000L,
                playCount = 2,
                skipCount = 0,
                lastPlayedAtMillis = fiveDaysAgo,
            ),
            SongPlayStatsEntity(
                trackKey = "third by artist|artist one",
                title = "Third By Artist",
                artist = "Artist One",
                videoId = "vid3",
                totalPlayTimeMs = 250L * 60_000L,
                playCount = 2,
                skipCount = 0,
                lastPlayedAtMillis = fiveDaysAgo,
            ),
            // Same canonical song with YouTube suffix should be dropped as duplicate.
            SongPlayStatsEntity(
                trackKey = "deep favorite (official video)|artist one",
                title = "Deep Favorite (Official Video)",
                artist = "Artist One",
                videoId = "vidDup",
                totalPlayTimeMs = 100L * 60_000L,
                playCount = 1,
                skipCount = 0,
                lastPlayedAtMillis = fiveDaysAgo,
            ),
            // Junk derivative title should never surface in For You.
            SongPlayStatsEntity(
                trackKey = "night jam (8d audio)|artist two",
                title = "Night Jam (8D Audio)",
                artist = "Artist Two",
                videoId = "vidJunk",
                totalPlayTimeMs = 950L * 60_000L,
                playCount = 5,
                skipCount = 0,
                lastPlayedAtMillis = fiveDaysAgo,
            ),
            // 5 minutes = sqrt(5) = 2.23 + 4.5 = 6.73 -> should rank AFTER 900-minute track.
            SongPlayStatsEntity(
                trackKey = "short snippet|artist three",
                title = "Short Snippet",
                artist = "Artist Three",
                videoId = "vidShort",
                totalPlayTimeMs = 5L * 60_000L,
                playCount = 3,
                skipCount = 0,
                lastPlayedAtMillis = fiveDaysAgo,
            ),
        )

        val statsRepo = mockk<SongPlayStatsRepository>()
        coEvery { statsRepo.mostPlayedSince(days = 90, limit = 400) } returns stats
        coEvery { statsRepo.recentlyPlayed(limit = 80) } returns emptyList()

        val result = ForYouRepository(statsRepo).forYou(limit = 10)
        val names = result.map { it.name }

        assertThat(names).doesNotContain("Night Jam (8D Audio)")
        assertThat(names).doesNotContain("Deep Favorite (Official Video)")
        assertThat(result.first().name).isEqualTo("Deep Favorite")
        assertThat(names.indexOf("Deep Favorite")).isLessThan(names.indexOf("Short Snippet"))
        // Artist One's 3rd consecutive item is broken up by Artist Three.
        assertThat(result[2].artist).isEqualTo("Artist Three")
        assertThat(result[3].name).isEqualTo("Third By Artist")
    }

    @Test
    fun discover_suppressesSkippedJunkAndCanonicalListenedTracksAndBoostsLocalAffinity() = runTest {
        val generateRepo = mockk<GenerateRepository>(relaxed = true)
        val tasteProfileProvider = mockk<TasteProfileProvider>()
        val innerTube = mockk<InnerTubeMusicApi>(relaxed = true)
        val ytAuth = mockk<YtMusicAuthManager>()
        val recRepo = mockk<RecommendationRepository>(relaxed = true)

        every { ytAuth.connection } returns MutableStateFlow(YtConnection.DISCONNECTED)
        coEvery { recRepo.isSpotifyActive() } returns false
        coEvery { generateRepo.savedPlaylistTrackKeys() } returns emptySet()
        coEvery { generateRepo.skippedTrackKeys() } returns setOf("hated song|artist x")
        coEvery { generateRepo.artistCompletionAffinity() } returns mapOf("favorite artist" to 1.4f)
        coEvery { generateRepo.filterRecommendationExclusions(any()) } answers { firstArg() }
        coEvery { generateRepo.preferPlaylistFreshness(any(), any(), any()) } answers {
            val tracks: List<GeneratedTrack> = firstArg()
            val limit: Int = secondArg()
            tracks.take(limit)
        }

        val profile = TasteProfile(
            topArtistNames = emptySet(),
            recentArtists = emptySet(),
            topTags = setOf("indie"),
            topTrackKeys = emptySet(),
            recentTrackKeys = emptySet(),
            topTracksRaw = emptyList(),
            recentTracksRaw = listOf(GeneratedTrack("Already Heard", "Seed Artist", null)),
            topArtistsRaw = emptyList(),
            builtAtMillis = System.currentTimeMillis(),
            hasPersonalSignals = false,
        )
        coEvery { tasteProfileProvider.get() } returns profile

        val candidates = listOf(
            GeneratedTrack("Already Heard (Official Video)", "Seed Artist", null),
            GeneratedTrack("Hated Song", "Artist X", null),
            GeneratedTrack("Gimmick Edit (Slowed + Reverb)", "Artist Y", null),
            GeneratedTrack("Fresh Gem", "Favorite Artist", null),
            GeneratedTrack("Decent Track", "Other Artist", null),
        )
        coEvery { generateRepo.fetchTagTracks(any(), any()) } returns candidates
        coEvery { recRepo.relatedFor(any(), any(), any(), any(), any()) } returns emptyList()

        val discover = DiscoverRepository(
            generateRepository = generateRepo,
            tasteProfileProvider = tasteProfileProvider,
            innerTube = innerTube,
            ytAuth = ytAuth,
            recommendationRepository = recRepo,
        )

        val batch = discover.nextBatch(count = 8)
        val batchNames = batch.map { it.name }

        assertThat(batchNames).doesNotContain("Already Heard (Official Video)")
        assertThat(batchNames).doesNotContain("Hated Song")
        assertThat(batchNames).doesNotContain("Gimmick Edit (Slowed + Reverb)")
        assertThat(batchNames).containsExactly("Fresh Gem", "Decent Track").inOrder()
    }
}
