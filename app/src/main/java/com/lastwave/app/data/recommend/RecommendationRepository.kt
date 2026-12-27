package com.lastwave.app.data.recommend

import android.util.Log
import com.lastwave.app.data.local.RecommendationSource
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.data.repository.RelatedGraphRepository
import com.lastwave.app.data.spotify.SpotifyPreferences
import com.lastwave.app.data.spotify.SpotifyRecommendationApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RecommendationRepository @Inject constructor(
    private val innerTube: InnerTubeMusicApi,
    private val relatedGraph: RelatedGraphRepository,
    private val spotifyRecommendations: SpotifyRecommendationApi,
    private val settingsPreferences: SettingsPreferences,
    private val spotifyPreferences: SpotifyPreferences,
) {
    private data class CachedMatch(
        val track: YouTubeMusicTrack,
        val cachedAtMs: Long,
    )

    private val matchCache = object : LinkedHashMap<String, CachedMatch>(MAX_MATCH_CACHE_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedMatch>?): Boolean =
            size > MAX_MATCH_CACHE_ENTRIES
    }

    suspend fun relatedFor(
        seedVideoId: String?,
        title: String,
        artist: String,
        limit: Int = 20,
        durationSeconds: Int? = null,
    ): List<YouTubeMusicTrack> {
        if (isSpotifyActive()) {
            val matched = spotifyTracks(title, artist, durationSeconds, limit)
            if (matched.size >= 3) return matched
            if (matched.size in 1..2 && !seedVideoId.isNullOrBlank()) {
                val needed = (limit - matched.size).coerceAtLeast(0)
                val fallback = if (needed > 0) {
                    cleanTracks(
                        tracks = relatedGraph.relatedFor(seedVideoId, limit = needed, prefetchStreams = false),
                        seedTitle = title,
                    )
                } else {
                    emptyList()
                }
                val existingIds = matched.mapTo(mutableSetOf()) { it.videoId }
                val existingCanonical = matched.mapTo(mutableSetOf()) { canonicalTrackKey(it) }
                return matched + fallback.filter { existingIds.add(it.videoId) && existingCanonical.add(canonicalTrackKey(it)) }
            }
            if (matched.isNotEmpty()) return matched
        }
        return seedVideoId?.takeIf { it.isNotBlank() }
            ?.let { id ->
                cleanTracks(
                    tracks = relatedGraph.relatedFor(id, limit, prefetchStreams = false),
                    seedTitle = title,
                )
            }
            .orEmpty()
    }

    suspend fun isSpotifyActive(): Boolean =
        settingsPreferences.settings.first().recommendationSource == RecommendationSource.SPOTIFY &&
            spotifyPreferences.isConnected.first()

    private suspend fun spotifyTracks(
        title: String,
        artist: String,
        durationSeconds: Int?,
        limit: Int,
    ): List<YouTubeMusicTrack> = try {
        val candidates = spotifyRecommendations.recommendationsFor(
            title = title,
            artist = artist,
            durationMs = durationSeconds?.toLong()?.times(1000L),
            limit = limit,
        )
        val rawMatched = coroutineScope {
            val semaphore = Semaphore(MAX_CONCURRENT_MATCHES)
            candidates.take(MAX_MATCH_CACHE_PER_CALL).map { candidate ->
                async {
                    val name = candidate.name?.takeIf { it.isNotBlank() } ?: return@async null
                    if (RecommendationQualityFilter.isJunkSuggestionTitle(name, title)) return@async null
                    val primaryArtist = candidate.artists.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: ""
                    val additionalArtists = candidate.artists.drop(1).mapNotNull { it.name?.takeIf(String::isNotBlank) }
                    val artists = if (additionalArtists.isNotEmpty() && !FEAT_REGEX.containsMatchIn(name)) {
                        if (primaryArtist.isNotBlank()) "$primaryArtist feat. ${additionalArtists.joinToString(", ")}" else additionalArtists.joinToString(", ")
                    } else {
                        primaryArtist.ifBlank {
                            candidate.artists.mapNotNull { it.name?.takeIf(String::isNotBlank) }.joinToString(", ")
                        }
                    }
                    val expectedDurationMs = candidate.duration_ms ?: candidate.durationMs
                    resolveCachedMatch(name, artists, expectedDurationMs, semaphore)
                }
            }.awaitAll().filterNotNull()
        }
        val matched = cleanTracks(rawMatched, seedTitle = title)
        Log.i(TAG, "Spotify -> ${matched.size}/${candidates.size} tracks matched on YouTube Music")
        matched
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Exception) {
        Log.w(TAG, "Spotify seeds unavailable, keeping YouTube Music: ${error.message}")
        emptyList()
    }

    private suspend fun resolveCachedMatch(
        name: String,
        artists: String,
        expectedDurationMs: Long?,
        semaphore: Semaphore,
    ): YouTubeMusicTrack? {
        val cacheKey = "${RecommendationQualityFilter.canonicalTitle(name)}|${artists.trim().lowercase()}|${expectedDurationMs?.div(2000L) ?: -1L}"
        val now = System.currentTimeMillis()
        synchronized(matchCache) {
            val hit = matchCache[cacheKey]
            if (hit != null) {
                if (now - hit.cachedAtMs < MATCH_CACHE_TTL_MS) return hit.track
                matchCache.remove(cacheKey)
            }
        }
        val resolved = semaphore.withPermit {
            innerTube.findBestMatchOrNull(
                name,
                artists,
                prefetchStreams = false,
                expectedDurationMs = expectedDurationMs,
            )
        } ?: return null
        synchronized(matchCache) {
            matchCache[cacheKey] = CachedMatch(resolved, System.currentTimeMillis())
        }
        return resolved
    }

    private fun cleanTracks(
        tracks: List<YouTubeMusicTrack>,
        seedTitle: String,
    ): List<YouTubeMusicTrack> {
        if (tracks.isEmpty()) return emptyList()
        val seenIds = HashSet<String>(tracks.size)
        val seenCanonical = HashSet<String>(tracks.size)
        return tracks.filter { track ->
            !RecommendationQualityFilter.isJunkSuggestionTitle(track.title, seedTitle) &&
                seenIds.add(track.videoId) &&
                seenCanonical.add(canonicalTrackKey(track))
        }
    }

    private fun canonicalTrackKey(track: YouTubeMusicTrack): String =
        "${RecommendationQualityFilter.canonicalTitle(track.title)}|${RecommendationQualityFilter.primaryArtistKey(track.artist)}"

    private companion object {
        const val TAG = "RecommendationRepository"
        const val MAX_CONCURRENT_MATCHES = 4
        const val MAX_MATCH_CACHE_PER_CALL = 24
        const val MAX_MATCH_CACHE_ENTRIES = 400
        const val MATCH_CACHE_TTL_MS = 6L * 60L * 60_000L
        val FEAT_REGEX = Regex("""\b(feat|ft|featuring)\b""", RegexOption.IGNORE_CASE)
    }
}
