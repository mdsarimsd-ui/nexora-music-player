package com.lastwave.app.data.recommend

import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared pure-Kotlin heuristics poweringNexora's recommendation, discovery,
 * and adaptive autoplay radio pipelines:
 * 1. Normalizes track keys and strips noisy YouTube suffixes ("Official Video", etc.).
 * 2. Filters derivative junk variants ("slowed + reverb", "1 hour", "nightcore", etc.)
 *    unless the listener explicitly seeded with that variant.
 * 3. Suppresses skip-heavy tracks consistently across Radio, Feed, and Mixes.
 * 4. Interleaves queues by primary artist so listeners never hear 3+ back-to-back songs
 *    by the exact same artist.
 * 5. Tracks live session momentum ([AdaptiveRadioSessionTracker]) to trigger an
 *    automatic mood pivot if consecutive early skips occur during radio playback.
 */
object RecommendationQualityFilter {

    private val JUNK_TOKENS = listOf(
        "slowed + reverb",
        "slowed and reverb",
        "slowed & reverb",
        "8d audio",
        "16d audio",
        "1 hour",
        "10 hours",
        "1hr loop",
        "loop version",
        "sped up",
        "nightcore",
        "bass boosted",
        "karaoke",
        "backing track",
        "ringtone",
        "reaction",
        "tutorial",
    )

    private val VIDEO_TAG_SUFFIX_REGEX = Regex(
        """\s*[\(\[](official(\s+music)?\s+video|official\s+audio|lyric\s+video|lyrics|visualizer|hd|4k|audio)[\)\]]""",
        RegexOption.IGNORE_CASE,
    )

    private val FEATURE_SPLIT_REGEX = Regex(
        """\s*(?:feat\.?|ft\.?|featuring|&|,|/|•|\sx\s)\s*""",
        RegexOption.IGNORE_CASE,
    )

    fun normalizedTrackKey(title: String, artist: String): String =
        "${title.trim()}|${artist.trim()}".lowercase()

    fun canonicalTitle(title: String): String =
        title.replace(VIDEO_TAG_SUFFIX_REGEX, "").trim().lowercase()

    fun primaryArtistKey(artist: String): String {
        val raw = artist.trim()
        if (raw.isEmpty()) return ""
        return FEATURE_SPLIT_REGEX.split(raw).firstOrNull()?.trim()?.lowercase().orEmpty()
    }

    /**
     * Returns true when [title] looks like a low-quality re-upload / gimmick edit
     * (slowed+reverb, 1-hour loop, 8D conversion, karaoke, reaction) and [seedTitle]
     * did not intentionally ask for that variant.
     */
    fun isJunkSuggestionTitle(title: String, seedTitle: String? = null): Boolean {
        val lower = title.lowercase()
        val seedLower = seedTitle?.lowercase().orEmpty()
        for (token in JUNK_TOKENS) {
            if (token in lower && token !in seedLower) {
                return true
            }
        }
        return false
    }

    fun isSkipSuppressed(title: String, artist: String, skippedKeys: Set<String>): Boolean {
        if (skippedKeys.isEmpty()) return false
        return normalizedTrackKey(title, artist) in skippedKeys
    }

    /**
     * Scores, de-duplicates by canonical title+artist, suppresses junk & high-skip
     * tracks, boosts completed artist affinity, and interleaves primary artists so
     * recommendations stay varied without clustering the same artist together.
     */
    fun <T> curateAndInterleave(
        items: List<T>,
        titleOf: (T) -> String,
        artistOf: (T) -> String,
        skippedKeys: Set<String> = emptySet(),
        artistAffinity: Map<String, Float> = emptyMap(),
        seedTitle: String? = null,
        maxConsecutiveSameArtist: Int = 1,
    ): List<T> {
        if (items.isEmpty()) return emptyList()

        val seenCanonical = LinkedHashSet<String>(items.size)
        val candidates = ArrayList<Pair<T, Double>>(items.size)
        val n = items.size.toDouble().coerceAtLeast(1.0)

        items.forEachIndexed { index, item ->
            val title = titleOf(item)
            val artist = artistOf(item)
            if (title.isBlank()) return@forEachIndexed
            if (isJunkSuggestionTitle(title, seedTitle)) return@forEachIndexed
            if (isSkipSuppressed(title, artist, skippedKeys)) return@forEachIndexed

            val canonicalKey = "${canonicalTitle(title)}|${primaryArtistKey(artist)}"
            if (!seenCanonical.add(canonicalKey)) return@forEachIndexed

            // Base relevance from upstream rank + artist completion affinity.
            val rankScore = (n - index) / n
            val artistScore = artistAffinity[primaryArtistKey(artist)]?.coerceIn(0f, 1.5f) ?: 0f
            candidates += item to (rankScore + artistScore * 0.85)
        }

        if (candidates.size <= 2) return candidates.map { it.first }
        candidates.sortByDescending { it.second }

        return interleaveByArtist(
            items = candidates.map { it.first },
            artistOf = artistOf,
            maxConsecutive = maxConsecutiveSameArtist,
        )
    }

    fun <T> interleaveByArtist(
        items: List<T>,
        artistOf: (T) -> String,
        maxConsecutive: Int = 1,
    ): List<T> {
        if (items.size <= 2) return items
        val limit = maxConsecutive.coerceAtLeast(1)
        val remaining = items.toMutableList()
        val result = ArrayList<T>(items.size)
        var lastArtist = ""
        var streak = 0

        while (remaining.isNotEmpty()) {
            var chosenIdx = -1
            for (i in remaining.indices) {
                val artistKey = primaryArtistKey(artistOf(remaining[i]))
                val wouldBreak = artistKey.isEmpty() || artistKey != lastArtist || streak < limit
                if (wouldBreak) {
                    chosenIdx = i
                    break
                }
            }
            if (chosenIdx < 0) chosenIdx = 0

            val picked = remaining.removeAt(chosenIdx)
            val pickedArtist = primaryArtistKey(artistOf(picked))
            if (pickedArtist.isNotEmpty() && pickedArtist == lastArtist) {
                streak += 1
            } else {
                lastArtist = pickedArtist
                streak = 1
            }
            result += picked
        }
        return result
    }
}

/**
 * Tracks real-time skip/completion momentum within the active listening session so
 * autoplay radio can pivot seamlessly away from tracks that aren't landing.
 */
class AdaptiveRadioSessionTracker(
    private val earlySkipThresholdMs: Long = 35_000L,
    private val engagementThresholdMs: Long = 55_000L,
    private val pivotSkipCount: Int = 2,
) {
    data class SeedRecord(
        val title: String,
        val artist: String,
        val videoId: String?,
        val recordedAtMs: Long,
    )

    private val consecutiveEarlySkips = AtomicInteger(0)
    private val positiveSeeds = ConcurrentLinkedDeque<SeedRecord>()
    private val sessionSkippedKeys = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    fun onTransition(
        title: String,
        artist: String,
        videoId: String?,
        listenedMs: Long,
        wasManualSkip: Boolean,
        wasCompletion: Boolean,
    ) {
        if (title.isBlank() || artist.isBlank()) return
        val key = RecommendationQualityFilter.normalizedTrackKey(title, artist)
        when {
            wasCompletion || listenedMs >= engagementThresholdMs -> {
                consecutiveEarlySkips.set(0)
                sessionSkippedKeys.remove(key)
                pushPositiveSeed(SeedRecord(title, artist, videoId, System.currentTimeMillis()))
            }
            wasManualSkip && listenedMs in 1_000L until earlySkipThresholdMs -> {
                consecutiveEarlySkips.incrementAndGet()
                sessionSkippedKeys.add(key)
            }
        }
    }

    fun shouldPivot(): Boolean = consecutiveEarlySkips.get() >= pivotSkipCount

    fun consumePivotSeeds(): List<SeedRecord> {
        consecutiveEarlySkips.set(0)
        return positiveSeeds.toList()
    }

    fun skippedKeysSnapshot(): Set<String> = synchronized(sessionSkippedKeys) {
        sessionSkippedKeys.toSet()
    }

    fun reset() {
        consecutiveEarlySkips.set(0)
        positiveSeeds.clear()
        synchronized(sessionSkippedKeys) { sessionSkippedKeys.clear() }
    }

    private fun pushPositiveSeed(record: SeedRecord) {
        val key = RecommendationQualityFilter.normalizedTrackKey(record.title, record.artist)
        positiveSeeds.removeAll { RecommendationQualityFilter.normalizedTrackKey(it.title, it.artist) == key }
        positiveSeeds.addFirst(record)
        while (positiveSeeds.size > 6) {
            positiveSeeds.pollLast()
        }
    }
}
