package com.lastwave.app.data.ai

import android.util.Log
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.local.AiPreferences
import com.lastwave.app.data.local.AiSettings
import com.lastwave.app.data.local.db.DownloadedTrackDao
import com.lastwave.app.data.local.db.DownloadedTrackEntity
import com.lastwave.app.data.local.db.SongPlayStatsDao
import com.lastwave.app.data.local.db.SongPlayStatsEntity
import com.lastwave.app.data.playlist.PlaylistRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Scrubs secrets, auth headers, signed URLs, emails, and host IPs before logs leave the device. */
internal object LogcatRedactor {
    private val headerRegex = Regex(
        """(?i)\b(Authorization|Proxy-Authorization|Cookie|Set-Cookie|x-goog-api-key|x-api-key)(\s*[:=]\s*)([^\r\n]+)""",
    )
    private val authSchemeRegex = Regex(
        """(?i)\b(Bearer|Basic)\s+[A-Za-z0-9\-._~+/]+=*""",
    )
    private val googleVideoUrlRegex = Regex(
        """https?://[^\s"'<>]*googlevideo\.com[^\s"'<>?]*\?[^\s"'<>]+""",
        RegexOption.IGNORE_CASE,
    )
    private val querySecretRegex = Regex(
        """(?i)\b(sig|signature|token|pot|access_token|refresh_token|id_token|api_key|apikey|key|auth|secret|password|session_key|sessionkey|sapisid|sapisidhash|hsid|ssid|apisid|sid|sp_dc|__secure-[a-z0-9_-]+)=([^&\s"'`,;)]+)""",
    )
    private val knownKeyPrefixRegex = Regex(
        """\b(?:AIza[0-9A-Za-z_\-]{20,}|sk-(?:or-|proj-|ant-)?[0-9A-Za-z_\-]{16,}|gsk_[0-9A-Za-z_\-]{16,}|ghp_[0-9A-Za-z]{20,}|ya29\.[0-9A-Za-z_\-\.]+)\b""",
    )
    private val jsonSecretRegex = Regex(
        """(?i)("?(?:api_?key|access_?token|refresh_?token|id_token|session_?key|client_?secret|password|cookie|authorization)"?\s*:\s*")([^"]+)(")""",
    )
    private val emailRegex = Regex(
        """\b[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}\b""",
    )
    private val ipv4Regex = Regex(
        """\b(?:25[0-5]|2[0-4]\d|1?\d?\d)(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}\b""",
    )
    // Match compressed IPv6 (contains "::") or full/partial 4+ group IPv6 without touching HH:MM:SS timestamps.
    private val ipv6Regex = Regex(
        """(?<![A-Za-z0-9:])(?:(?:[0-9a-fA-F]{1,4}:){7}[0-9a-fA-F]{1,4}|(?:[0-9a-fA-F]{1,4}:){1,7}:|(?:[0-9a-fA-F]{1,4}:){1,6}:[0-9a-fA-F]{1,4}|(?:[0-9a-fA-F]{1,4}:){1,5}(?::[0-9a-fA-F]{1,4}){1,2}|(?:[0-9a-fA-F]{1,4}:){1,4}(?::[0-9a-fA-F]{1,4}){1,3}|(?:[0-9a-fA-F]{1,4}:){1,3}(?::[0-9a-fA-F]{1,4}){1,4}|(?:[0-9a-fA-F]{1,4}:){1,2}(?::[0-9a-fA-F]{1,4}){1,5}|[0-9a-fA-F]{1,4}:(?::[0-9a-fA-F]{1,4}){1,6}|:(?::[0-9a-fA-F]{1,4}){1,7}|::(?:[fF]{4}(?::0{1,4})?:)?(?:25[0-5]|2[0-4]\d|1?\d?\d)(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3})(?![A-Za-z0-9:])""",
    )

    fun redact(raw: String): String {
        if (raw.isEmpty()) return raw
        return raw
            .replace(headerRegex) { "${it.groupValues[1]}${it.groupValues[2]}[REDACTED]" }
            .replace(authSchemeRegex) { "${it.groupValues[1]} [REDACTED]" }
            .replace(googleVideoUrlRegex) { match ->
                match.value.substringBefore('?') + "?[REDACTED]"
            }
            .replace(querySecretRegex) { "${it.groupValues[1]}=[REDACTED]" }
            .replace(jsonSecretRegex) { "${it.groupValues[1]}[REDACTED]${it.groupValues[3]}" }
            .replace(knownKeyPrefixRegex, "[REDACTED_KEY]")
            .replace(emailRegex, "[REDACTED_EMAIL]")
            .replace(ipv6Regex, "[REDACTED_IP]")
            .replace(ipv4Regex, "[REDACTED_IP]")
    }
}

/** A playlist the AI built from the listener's own library snapshot. */
data class AiPlaylistSuggestion(
    val name: String,
    val subtitle: String,
    val note: String,
    val tracks: List<GeneratedTrack>,
)

@Serializable
private data class AiSuggestionDto(
    val name: String = "",
    val subtitle: String = "",
    val note: String = "",
    val tracks: List<AiTrackDto> = emptyList(),
)

@Serializable
private data class AiTrackDto(
    val title: String = "",
    val artist: String = "",
    val album: String? = null,
)

/**
 * The app's built-in AI assistant. Grounded on the user's own data: play
 * stats, downloaded songs and saved playlists are summarized into a compact
 * snapshot, the user's own AI provider fills in the intelligence, and the
 * result is applied through the app's normal repositories. Playback logs are
 * redacted and summarized for the diagnosis mode. Everything runs only when the
 * user has enabled the assistant and pasted their own API key.
 */
/** AI providers the app can talk to, and the key shapes that select them. */
enum class AiProvider(val keyPrefix: String, val baseUrl: String, val defaultModel: String) {
    GEMINI("AIza", "https://generativelanguage.googleapis.com", "gemini-3.8-flash"),
    OPENAI("sk-", "https://api.openai.com/v1", "gpt-4o-mini"),
    GROQ("gsk_", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"),
    OPENROUTER("sk-or-", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini"),
}

/** Reads the pasted key's own shape: whatever the user has works, no setting needed. */
fun detectAiProvider(apiKey: String): AiProvider = when {
    apiKey.startsWith(AiProvider.OPENROUTER.keyPrefix) -> AiProvider.OPENROUTER
    apiKey.startsWith(AiProvider.GROQ.keyPrefix) -> AiProvider.GROQ
    apiKey.startsWith(AiProvider.GEMINI.keyPrefix) -> AiProvider.GEMINI
    apiKey.startsWith(AiProvider.OPENAI.keyPrefix) -> AiProvider.OPENAI
    else -> AiProvider.GEMINI
}

@Singleton
class AiAssistantRepository @Inject constructor(
    private val aiPreferences: AiPreferences,
    private val geminiClient: GeminiClient,
    private val openAiClient: OpenAiCompatClient,
    private val songPlayStatsDao: SongPlayStatsDao,
    private val downloadedTrackDao: DownloadedTrackDao,
    private val playlistRepository: PlaylistRepository,
) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private suspend inline fun <T> suspendResult(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(error)
    }

    /** Routes to the right provider for the saved key, model defaulted per provider. */
    private suspend fun callModel(
        apiKey: String,
        model: String,
        system: String,
        prompt: String,
    ): Result<String> {
        val provider = detectAiProvider(apiKey)
        val resolved = when (provider) {
            AiProvider.GEMINI -> if (model.isBlank()) provider.defaultModel else model
            else -> if (model.isBlank() || model.startsWith("gemini")) provider.defaultModel else model
        }
        return when (provider) {
            AiProvider.GEMINI -> geminiClient.generate(apiKey, resolved, system, prompt)
            else -> openAiClient.generate(provider.baseUrl, apiKey, resolved, system, prompt)
        }
    }

    /** Free-form ask: "what should I listen to tonight?" and similar. */
    suspend fun ask(prompt: String): Result<String> = withContext(Dispatchers.IO) {
        suspendResult {
            val settings = usableSettings()
            callModel(
                settings.apiKey,
                settings.model,
                ASSISTANT_SYSTEM_PROMPT,
                prompt,
            ).getOrThrow()
        }
    }

    /** Builds a playlist from the library snapshot for a mood-style request. */
    suspend fun suggestPlaylist(userPrompt: String): Result<AiPlaylistSuggestion> =
        withContext(Dispatchers.IO) {
            suspendResult {
                val settings = usableSettings()
                val library = loadLibraryData()
                val snapshot = formatLibrarySnapshot(library)
                val prompt = buildString {
                    appendLine("Listener's music snapshot:")
                    appendLine(snapshot)
                    appendLine()
                    append("Request: ").append(userPrompt)
                }
                val answer = callModel(
                    settings.apiKey,
                    settings.model,
                    PLAYLIST_SYSTEM_PROMPT,
                    prompt,
                ).getOrThrow()
                parseSuggestion(answer, toTrackRefs(library))
            }
        }

    /** Summarizes recent redacted warning/error logs so playback problems make sense. */
    suspend fun diagnosePlayback(): Result<String> = withContext(Dispatchers.IO) {
        suspendResult {
            val settings = usableSettings()
            val prompt = buildString {
                appendLine("These are the last redacted warning/error log lines from the listener's music player app.")
                appendLine("Explain in plain language what is going wrong, list likely causes, and suggest what to try, as short bullet points.")
                appendLine()
                append(recentLogs())
            }
            callModel(settings.apiKey, settings.model, DIAGNOSE_SYSTEM_PROMPT, prompt).getOrThrow()
        }
    }

    /** Connectivity check for the settings screen. */
    suspend fun testKey(settings: AiSettings): Result<String> =
        callModel(
            settings.apiKey,
            settings.model,
            "You are a connection test. Reply with exactly: OK",
            "Reply with exactly: OK",
        )

    /** Persists an AI playlist through the normal playlist pipeline. */
    suspend fun saveSuggestedPlaylist(suggestion: AiPlaylistSuggestion): Result<Long> =
        withContext(Dispatchers.IO) {
            suspendResult {
                playlistRepository.save(
                    title = suggestion.name.ifBlank { "AI Playlist" },
                    subtitle = suggestion.subtitle,
                    mode = "custom",
                    tracks = suggestion.tracks,
                ).id
            }
        }

    private suspend fun usableSettings(): AiSettings {
        val settings = aiPreferences.settings.first()
        if (!settings.isUsable) {
            throw IllegalStateException(
                "AI assistant is off. Enable it and add your own API key in Settings > AI Assistant.",
            )
        }
        return settings
    }

    private data class LibraryData(
        val stats: List<SongPlayStatsEntity>,
        val downloads: List<DownloadedTrackEntity>,
        val playlistNames: List<String>,
    )

    private suspend fun loadLibraryData(): LibraryData {
        val stats = try {
            songPlayStatsDao.getAll()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            emptyList()
        }
        val downloads = try {
            downloadedTrackDao.getAllList()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            emptyList()
        }
        val playlistNames = try {
            playlistRepository.getAll().map { p -> p.title }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            emptyList()
        }
        return LibraryData(stats = stats, downloads = downloads, playlistNames = playlistNames)
    }

    private fun formatLibrarySnapshot(data: LibraryData): String = buildString {
        appendLine("TOP_PLAYED (title | artist | playCount | listenedMinutes | oftenSkipped):")
        data.stats.sortedByDescending { it.totalPlayTimeMs }.take(120).forEach { s ->
            appendLine(
                "- ${s.title} | ${s.artist} | ${s.playCount} | ${s.totalPlayTimeMs / 60000L}" +
                    if (s.skipCount > s.playCount) " | yes" else "",
            )
        }
        appendLine("LOCAL_SONGS (title | artist | album):")
        data.downloads.take(150).forEach { d ->
            appendLine("- ${d.title} | ${d.artist} | ${d.album.ifBlank { "-" }}")
        }
        if (data.playlistNames.isNotEmpty()) {
            appendLine("SAVED_PLAYLISTS: ${data.playlistNames.take(30).joinToString(", ")}")
        }
    }

    internal fun parseSuggestion(answer: String, known: List<TrackRef>): AiPlaylistSuggestion {
        val cleaned = answer
            .replace("```json", "")
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) {
            throw IllegalStateException("The AI did not return a playlist. Try rephrasing the request.")
        }
        val dto = json.decodeFromString<AiSuggestionDto>(cleaned.substring(start, end + 1))
        if (dto.tracks.isEmpty()) {
            throw IllegalStateException("The AI returned a playlist with no songs. Try again.")
        }
        // Ground every track in the listener's own data where possible so the
        // saved playlist opens with correct artwork and metadata. Unmatched
        // suggestions keep their AI-provided names; the playlist pipeline
        // backfills their video ids from a YouTube search on first read.
        val tracks = dto.tracks.mapNotNull { dtoTrack ->
            if (dtoTrack.title.isBlank()) return@mapNotNull null
            val match = known.firstOrNull { ref ->
                norm(ref.title) == norm(dtoTrack.title) ||
                    (norm(ref.artist) == norm(dtoTrack.artist) && norm(ref.title).contains(norm(dtoTrack.title)))
            } ?: known.firstOrNull { ref ->
                norm(ref.title).startsWith(norm(dtoTrack.title)) && ref.title.length <= dtoTrack.title.length + 12
            }
            GeneratedTrack(
                name = match?.title ?: dtoTrack.title.trim(),
                artist = match?.artist ?: dtoTrack.artist.trim(),
                album = match?.album ?: dtoTrack.album?.takeIf { it.isNotBlank() },
                artworkUrl = null,
                url = "",
            )
        }
        if (tracks.isEmpty()) {
            throw IllegalStateException("The AI returned a playlist with no songs. Try again.")
        }
        return AiPlaylistSuggestion(
            name = dto.name.trim().ifBlank { "AI Playlist" },
            subtitle = dto.subtitle.trim(),
            note = dto.note.trim(),
            tracks = tracks,
        )
    }

    private fun toTrackRefs(data: LibraryData): List<TrackRef> = buildList {
        for (d in data.downloads) {
            add(TrackRef(title = d.title, artist = d.artist, album = d.album.takeIf { a -> a.isNotBlank() }))
        }
        for (s in data.stats) add(TrackRef(title = s.title, artist = s.artist, album = null))
    }

    internal data class TrackRef(val title: String, val artist: String, val album: String?)

    private fun norm(value: String): String =
        value.lowercase().trim().replace(Regex("\\s+"), " ")

    private fun recentLogs(): String {
        var process: Process? = null
        return try {
            process = ProcessBuilder("logcat", "-d", "-t", "400")
                .redirectErrorStream(true)
                .start()
            val output = StringBuffer()
            val readerThread = Thread {
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            synchronized(output) {
                                output.append(line).append('\n')
                                if (output.length > MAX_RAW_LOG_CHARS) {
                                    output.delete(0, output.length - MAX_RAW_LOG_CHARS)
                                }
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = process.waitFor(LOGCAT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroy()
                if (process.isAlive) process.destroyForcibly()
            }
            readerThread.join(1_000L)
            // Redact the full captured tail before truncating so boundary splits cannot leak secrets.
            val raw = synchronized(output) { output.toString() }
            val redacted = LogcatRedactor.redact(raw)
            redacted.takeLast(MAX_SENT_LOG_CHARS).ifBlank { "(no logs available)" }
        } catch (error: Exception) {
            "(no logs available: ${error.javaClass.simpleName})"
        } finally {
            process?.let { proc ->
                runCatching {
                    proc.destroy()
                    if (proc.isAlive) proc.destroyForcibly()
                }
            }
        }
    }

    private companion object {
        const val TAG = "AiAssistant"
        const val LOGCAT_TIMEOUT_SECONDS = 5L
        const val MAX_RAW_LOG_CHARS = 32_000
        const val MAX_SENT_LOG_CHARS = 6_000

        val ASSISTANT_SYSTEM_PROMPT = """
            You are the built-in AI assistant of Nexora, an Android music player.
            You help the listener with their music: suggestions, playlists, app questions.
            Answer in plain short text, no markdown headings, no preamble.
        """.trimIndent()

        val PLAYLIST_SYSTEM_PROMPT = """
            You are the AI DJ of the Nexora music player.
            You get the listener's music snapshot (top played, local songs, saved playlists) and a request.
            Reply with ONLY minified JSON, no prose, no code fences, shaped exactly:
            {"name":"short playlist name","subtitle":"one line","note":"one line why this fits","tracks":[{"title":"...","artist":"..."}]}
            Rules: 12-20 tracks. Prefer songs that appear in the snapshot; you may add a few new songs that clearly fit the request.
            Never invent a song that shares a title with a snapshot song but a different artist.
        """.trimIndent()

        val DIAGNOSE_SYSTEM_PROMPT = """
            You are a debugging assistant inside the Nexora Android music player.
            The user is not a developer. Explain log findings in plain language, briefly, and give practical next steps.
        """.trimIndent()
    }
}
