package com.lastwave.app.data.repository

import com.lastwave.app.data.local.db.SongPlayStatsDao
import com.lastwave.app.data.local.db.SongPlayStatsEntity
import javax.inject.Inject
import javax.inject.Singleton

private fun trackKeyOf(title: String, artist: String) = "${title.trim()}|${artist.trim()}".lowercase()

/**
 * Local listening-behavior tracker: real accumulated listened time per track
 * plus how often it gets skipped. This is the signal LocalTasteSuggestionEngine
 * scores on, independent of any Last.fm/YouTube account. MusicPlayer calls
 * [recordListenedMs] on every track transition and [recordSkip] when a track
 * is abandoned early.
 */
@Singleton
class SongPlayStatsRepository @Inject constructor(
    private val dao: SongPlayStatsDao,
) {
    @Volatile private var cachedSkippedKeys: Set<String> = emptySet()
    @Volatile private var cachedArtistAffinity: Map<String, Float> = emptyMap()
    @Volatile private var cacheExpiresAtMs: Long = 0L

    suspend fun recordListenedMs(
        title: String,
        artist: String,
        videoId: String?,
        artworkUrl: String?,
        listenedMs: Long,
        completed: Boolean,
    ) {
        if (title.isBlank() || artist.isBlank() || listenedMs <= 0L) return
        if (artist.equals("Podcast", ignoreCase = true)) return
        val key = trackKeyOf(title, artist)
        val existing = dao.find(key)
        dao.upsert(
            (existing ?: SongPlayStatsEntity(trackKey = key, title = title, artist = artist)).copy(
                videoId = videoId ?: existing?.videoId,
                artworkUrl = artworkUrl ?: existing?.artworkUrl,
                totalPlayTimeMs = (existing?.totalPlayTimeMs ?: 0L) + listenedMs,
                playCount = (existing?.playCount ?: 0) + if (completed) 1 else 0,
                lastPlayedAtMillis = System.currentTimeMillis(),
            ),
        )
        cacheExpiresAtMs = 0L
    }

    suspend fun recordSkip(title: String, artist: String, videoId: String?) {
        if (title.isBlank() || artist.isBlank()) return
        if (artist.equals("Podcast", ignoreCase = true)) return
        val key = trackKeyOf(title, artist)
        val existing = dao.find(key)
        dao.upsert(
            (existing ?: SongPlayStatsEntity(trackKey = key, title = title, artist = artist)).copy(
                videoId = videoId ?: existing?.videoId,
                skipCount = (existing?.skipCount ?: 0) + 1,
                lastPlayedAtMillis = System.currentTimeMillis(),
            ),
        )
        cacheExpiresAtMs = 0L
    }

    suspend fun mostPlayedSince(days: Int = 30, limit: Int = 100): List<SongPlayStatsEntity> =
        dao.mostPlayedSince(System.currentTimeMillis() - days * 86_400_000L, limit)

    suspend fun recentlyPlayed(limit: Int = 20): List<SongPlayStatsEntity> = dao.recentlyPlayed(limit)

    suspend fun skipCountFor(title: String, artist: String): Int =
        dao.find(trackKeyOf(title, artist))?.skipCount ?: 0

    suspend fun skippedTrackKeys(): Set<String> {
        ensureCachesFresh()
        return cachedSkippedKeys
    }

    suspend fun completedArtistAffinity(): Map<String, Float> {
        ensureCachesFresh()
        return cachedArtistAffinity
    }

    suspend fun recentCompletedSeeds(limit: Int = 8): List<SongPlayStatsEntity> {
        val skipped = skippedTrackKeys()
        return dao.recentlyCompleted(limit * 2)
            .filterNot { it.trackKey in skipped }
            .take(limit)
    }

    private suspend fun ensureCachesFresh() {
        val now = System.currentTimeMillis()
        if (now < cacheExpiresAtMs) return
        val allStats = runCatching { dao.getAll() }.getOrDefault(emptyList())
        val skips = HashSet<String>()
        val artistRaw = HashMap<String, Float>()
        for (row in allStats) {
            if (row.skipCount >= 2 && row.skipCount * 2 >= row.playCount + 1) {
                skips.add(row.trackKey)
            }
            val artistKey = com.lastwave.app.data.recommend.RecommendationQualityFilter
                .primaryArtistKey(row.artist)
            if (artistKey.isNotEmpty() && (row.playCount > 0 || row.totalPlayTimeMs >= 60_000L)) {
                val mins = (row.totalPlayTimeMs.coerceAtLeast(0L) / 60_000f)
                val gain = kotlin.math.sqrt(mins) * 0.25f + row.playCount * 0.2f - row.skipCount * 0.35f
                if (gain > 0f) {
                    artistRaw[artistKey] = (artistRaw[artistKey] ?: 0f) + gain
                }
            }
        }
        val maxAffinity = artistRaw.values.maxOrNull()?.coerceAtLeast(1f) ?: 1f
        cachedSkippedKeys = skips
        cachedArtistAffinity = artistRaw.mapValues { (_, v) -> (v / maxAffinity * 1.25f).coerceIn(0f, 1.5f) }
        cacheExpiresAtMs = now + 60_000L
    }
}
