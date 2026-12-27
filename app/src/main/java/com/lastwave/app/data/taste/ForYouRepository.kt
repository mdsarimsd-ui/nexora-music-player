package com.lastwave.app.data.taste

import com.lastwave.app.data.local.db.SongPlayStatsEntity
import com.lastwave.app.data.repository.HomeTrack
import com.lastwave.app.data.repository.SongPlayStatsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/**
 * Nexora's own taste engine: the first module written from scratch for this
 * fork. Turns the local listening ledger (accumulated listened time, play
 * counts, skips, and when each track was last returned to) into a ranked
 * "For you" list. No Last.fm or YouTube account needed.
 *
 * The score is deliberately simple and explainable:
 *  - Core weight = sqrt(total listened minutes) + plays x 1.5: how much you
 *    actually lived in this track.
 *  - Skip gate: tracks skipped on a third or more of their plays are out —
 *    a song you keep skipping is not a recommendation.
 *  - Rediscovery curve: favorites untouched for 2-45 days get a boost (old
 *    enough to feel new again), yesterday's rotation is held back (you are
 *    already there), and long-forgotten tracks fade gently.
 */
@Singleton
class ForYouRepository @Inject constructor(
    private val songPlayStats: SongPlayStatsRepository,
) {
    suspend fun forYou(limit: Int = 40): List<HomeTrack> {
        val now = System.currentTimeMillis()
        val pool = LinkedHashMap<String, SongPlayStatsEntity>()
        songPlayStats.mostPlayedSince(days = 90, limit = 400).forEach { pool[it.trackKey] = it }
        songPlayStats.recentlyPlayed(limit = 80).forEach { entity -> pool.putIfAbsent(entity.trackKey, entity) }

        val scored = ArrayList<Pair<SongPlayStatsEntity, Float>>(pool.size)
        for (entry in pool.values) {
            if (entry.title.isBlank() || entry.artist.isBlank()) continue
            if (entry.artist.equals("Podcast", ignoreCase = true)) continue
            // Barely heard: no taste signal yet.
            if (entry.playCount <= 0 && entry.totalPlayTimeMs < 60_000L) continue
            // Skip-heavy: the skip record says no.
            if (entry.skipCount >= 3 && entry.skipCount * 3 >= entry.playCount * 2) continue

            val daysIdle = ((now - entry.lastPlayedAtMillis).coerceAtLeast(0L)) / 86_400_000L
            val rediscovery = when {
                daysIdle < 2L -> 0.72f
                daysIdle <= 45L -> 1.35f
                daysIdle <= 120L -> 1.00f
                else -> 0.82f
            }
            if (!com.lastwave.app.data.recommend.RecommendationQualityFilter.isJunkSuggestionTitle(entry.title)) {
                val listenedMinutes = entry.totalPlayTimeMs.coerceAtLeast(0L) / 60_000f
                val core = sqrt(listenedMinutes) + entry.playCount * 1.5f
                scored += entry to core * rediscovery
            }
        }

        val seenCanonical = HashSet<String>(scored.size)
        val dedupedTop = scored
            .sortedByDescending { it.second }
            .asSequence()
            .map { it.first }
            .filter { entry ->
                val canonical = "${com.lastwave.app.data.recommend.RecommendationQualityFilter.canonicalTitle(entry.title)}|" +
                    com.lastwave.app.data.recommend.RecommendationQualityFilter.primaryArtistKey(entry.artist)
                seenCanonical.add(canonical)
            }
            .take(limit * 2)
            .toList()

        return com.lastwave.app.data.recommend.RecommendationQualityFilter.interleaveByArtist(
            items = dedupedTop,
            artistOf = { it.artist },
            maxConsecutive = 2,
        )
            .take(limit)
            .map { entry ->
                HomeTrack(
                    name = entry.title,
                    artist = entry.artist,
                    artworkUrl = entry.artworkUrl,
                    timestampMillis = null,
                    playCount = entry.playCount,
                    videoId = entry.videoId,
                )
            }
    }
}
