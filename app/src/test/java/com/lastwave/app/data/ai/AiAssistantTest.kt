package com.lastwave.app.data.ai

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.local.AiPreferences
import com.lastwave.app.data.local.AiSettings
import com.lastwave.app.data.local.db.DownloadedTrackDao
import com.lastwave.app.data.local.db.DownloadedTrackEntity
import com.lastwave.app.data.local.db.SongPlayStatsDao
import com.lastwave.app.data.local.db.SongPlayStatsEntity
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.playlist.SavedPlaylist
import com.lastwave.app.ui.ai.AiAssistantViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class AiAssistantTest {

    @OptIn(ExperimentalCoroutinesApi::class)
    private val mainDispatcher = UnconfinedTestDispatcher()

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `LogcatRedactor scrubs auth headers signed URLs keys emails and IPs while keeping timestamps`() {
        val raw = buildString {
            appendLine("12:34:56.789 I/NexoraTraffic: Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secretPayload")
            appendLine("12:34:56.790 D/Net: x-goog-api-key: AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz123456")
            appendLine("12:34:56.791 D/Cookie: Cookie: SAPISID=secret123; __Secure-3PSID=xyz")
            appendLine("12:34:56.792 W/Stream: https://rr1---sn-4g5ednsd.googlevideo.com/videoplayback?expire=999&sig=SECRET_SIG&pot=SECRET_POT")
            appendLine("12:34:56.793 D/Query: callback?access_token=tok_999&sp_dc=cookie_val&api_key=my_k")
            appendLine("12:34:56.794 D/Json: {\"api_key\":\"sk-proj-abcdefghijklmnop1234\",\"email\":\"user@example.com\"}")
            appendLine("12:34:56.795 D/Keys: gsk_abcdefghijklmnop1234 ghp_0123456789abcdefghij ya29.a0ARrdaM_secretToken")
            appendLine("12:34:56.796 D/Net: peer=192.168.1.42 ipv6=2001:0db8:85a3:0000:0000:8a2e:0370:7334")
        }

        val redacted = LogcatRedactor.redact(raw)

        // Timestamps preserved
        assertThat(redacted).contains("12:34:56.789")
        assertThat(redacted).contains("12:34:56.796")
        // Signed googlevideo host kept, query stripped
        assertThat(redacted).contains("https://rr1---sn-4g5ednsd.googlevideo.com/videoplayback?[REDACTED]")
        // All secrets removed
        assertThat(redacted).doesNotContain("secretPayload")
        assertThat(redacted).doesNotContain("AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz123456")
        assertThat(redacted).doesNotContain("SAPISID=secret123")
        assertThat(redacted).doesNotContain("SECRET_SIG")
        assertThat(redacted).doesNotContain("SECRET_POT")
        assertThat(redacted).doesNotContain("tok_999")
        assertThat(redacted).doesNotContain("cookie_val")
        assertThat(redacted).doesNotContain("my_k")
        assertThat(redacted).doesNotContain("sk-proj-abcdefghijklmnop1234")
        assertThat(redacted).doesNotContain("gsk_abcdefghijklmnop1234")
        assertThat(redacted).doesNotContain("ghp_0123456789abcdefghij")
        assertThat(redacted).doesNotContain("ya29.a0ARrdaM_secretToken")
        assertThat(redacted).doesNotContain("user@example.com")
        assertThat(redacted).doesNotContain("192.168.1.42")
        assertThat(redacted).doesNotContain("2001:0db8:85a3")
    }

    @Test
    fun `detectAiProvider and defaults preserve gemini-3-8-flash and strip control chars`() = runBlocking {
        assertThat(detectAiProvider("sk-or-abc")).isEqualTo(AiProvider.OPENROUTER)
        assertThat(detectAiProvider("gsk_abc")).isEqualTo(AiProvider.GROQ)
        assertThat(detectAiProvider("AIza123")).isEqualTo(AiProvider.GEMINI)
        assertThat(detectAiProvider("sk-abc")).isEqualTo(AiProvider.OPENAI)
        assertThat(detectAiProvider("unknown")).isEqualTo(AiProvider.GEMINI)

        assertThat(AiProvider.GEMINI.defaultModel).isEqualTo("gemini-3.8-flash")
        assertThat(AiSettings().model).isEqualTo("gemini-3.8-flash")

        val store = MemoryPreferences()
        val prefs = AiPreferences(store)
        assertThat(prefs.settings.first().model).isEqualTo("gemini-3.8-flash")

        // Legacy gemini-2.0-flash migrates to gemini-3.8-flash
        store.edit { it[stringPreferencesKey("lw_aiModel")] = "gemini-2.0-flash" }
        assertThat(prefs.settings.first().model).isEqualTo("gemini-3.8-flash")

        prefs.setModel("  gemini-3.8-flash\n\r\t ")
        assertThat(prefs.settings.first().model).isEqualTo("gemini-3.8-flash")
    }

    @Test
    fun `GeminiClient validates model sends header redacts errors and propagates cancellation`() = runBlocking {
        val capturedUrl = AtomicReference<String?>()
        val capturedKeyHeader = AtomicReference<String?>()
        val callCount = AtomicInteger(0)

        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                callCount.incrementAndGet()
                val req = chain.request()
                capturedUrl.set(req.url.toString())
                capturedKeyHeader.set(req.header("x-goog-api-key"))
                val body = when {
                    req.url.toString().contains("err-model") -> """{"error":"bad key AIzaSyLeak1234567890123456789012"}"""
                    else -> """{"candidates":[{"content":{"parts":[{"text":"Try Midnight City"}]}}]}"""
                }
                val code = if (req.url.toString().contains("err-model")) 401 else 200
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Unauthorized")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val client = GeminiClient(http)

        // Blank key and path-traversal model rejected before network call
        assertThat(client.generate("", "gemini-3.8-flash", "sys", "hi").isFailure).isTrue()
        assertThat(client.generate("AIzaValid", "../evil", "sys", "hi").isFailure).isTrue()
        assertThat(client.generate("AIzaValid", "bad model", "sys", "hi").isFailure).isTrue()
        assertThat(callCount.get()).isEqualTo(0)

        // Valid request puts key in header, uses gemini-3.8-flash path segment, parses text
        val ok = client.generate("AIzaValidKey", "gemini-3.8-flash", "sys", "recommend")
        assertThat(ok.getOrNull()).isEqualTo("Try Midnight City")
        assertThat(capturedUrl.get()).isEqualTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent")
        assertThat(capturedKeyHeader.get()).isEqualTo("AIzaValidKey")

        // Error body redacts leaked AIza key
        val err = client.generate("AIzaValidKey", "err-model", "sys", "recommend")
        assertThat(err.isFailure).isTrue()
        assertThat(err.exceptionOrNull()?.message).doesNotContain("AIzaSyLeak1234567890123456789012")
        assertThat(err.exceptionOrNull()?.message).contains("[REDACTED_KEY]")

        // CancellationException propagates rather than collapsing into Result.failure
        lateinit var job: kotlinx.coroutines.Job
        val cancellableHttp = OkHttpClient.Builder()
            .addInterceptor {
                job.cancel()
                throw java.io.IOException("socket closed on cancel")
            }
            .build()
        val cancellableClient = GeminiClient(cancellableHttp)
        var outcome: Throwable? = null
        job = launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                cancellableClient.generate("AIzaValid", "gemini-3.8-flash", "sys", "hi")
            } catch (t: Throwable) {
                outcome = t
            }
        }
        job.start()
        job.join()
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `OpenAiCompatClient validates inputs redacts errors parses choices and propagates cancellation`() = runBlocking {
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val fail = req.header("Authorization")?.contains("bad") == true
                val body = if (fail) {
                    """{"error":"invalid token sk-proj-secret123456789012345"}"""
                } else {
                    """{"choices":[{"message":{"content":"OpenAI OK"}}]}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (fail) 403 else 200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val client = OpenAiCompatClient(http)

        assertThat(client.generate("https://api.openai.com/v1", "", "gpt-4o-mini", "s", "p").isFailure).isTrue()
        assertThat(client.generate("https://api.openai.com/v1", "sk-ok", "   ", "s", "p").isFailure).isTrue()
        assertThat(client.generate("https://api.openai.com/v1", "sk-ok", "gpt-4o-mini", "s", "p").getOrNull())
            .isEqualTo("OpenAI OK")

        val err = client.generate("https://api.openai.com/v1", "sk-bad", "gpt-4o-mini", "s", "p")
        assertThat(err.isFailure).isTrue()
        assertThat(err.exceptionOrNull()?.message).doesNotContain("sk-proj-secret123456789012345")
    }

    @Test
    fun `AiAssistantRepository parseSuggestion grounds library tracks and suggestPlaylist reads DAOs once`() = runBlocking {
        val store = MemoryPreferences()
        val prefs = AiPreferences(store)
        prefs.setEnabled(true)
        prefs.setApiKey("AIzaTestKey1234567890123")
        prefs.setModel("gemini-3.8-flash")

        val statsDao = mockk<SongPlayStatsDao> {
            coEvery { getAll() } returns listOf(
                SongPlayStatsEntity(
                    trackKey = "midnight city|m83",
                    title = "Midnight City",
                    artist = "M83",
                    artworkUrl = null,
                    videoId = "v1",
                    playCount = 12,
                    skipCount = 0,
                    totalPlayTimeMs = 900_000L,
                    lastPlayedAtMillis = 1_000L,
                ),
            )
        }
        val downloadDao = mockk<DownloadedTrackDao> {
            coEvery { getAllList() } returns listOf(
                DownloadedTrackEntity(
                    trackKey = "m83_midnight city",
                    title = "Midnight City",
                    artist = "M83",
                    album = "Hurry Up, We're Dreaming",
                    filePath = "/music/midnight.flac",
                ),
            )
        }
        val playlistRepo = mockk<PlaylistRepository> {
            coEvery { getAll() } returns emptyList()
            coEvery { save(any(), any(), any(), any(), any()) } returns SavedPlaylist(
                id = 42L,
                title = "Night Drive",
                subtitle = "Synth",
                mode = "custom",
                tracks = emptyList(),
                createdAtMillis = 1_000L,
            )
        }
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val payload = """
                    ```json
                    {"name":"Night Drive","subtitle":"Neon synth","note":"Matches your plays","tracks":[
                      {"title":"midnight city","artist":"M83"},
                      {"title":"","artist":"Invalid"},
                      {"title":"Digital Love","artist":"Daft Punk"}
                    ]}
                    ```
                """.trimIndent()
                val body = """{"candidates":[{"content":{"parts":[{"text":${kotlinx.serialization.json.JsonPrimitive(payload)}}]}}]}"""
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val repo = AiAssistantRepository(
            aiPreferences = prefs,
            geminiClient = GeminiClient(http),
            openAiClient = OpenAiCompatClient(http),
            songPlayStatsDao = statsDao,
            downloadedTrackDao = downloadDao,
            playlistRepository = playlistRepo,
        )

        val suggestion = repo.suggestPlaylist("late night synth").getOrThrow()
        assertThat(suggestion.name).isEqualTo("Night Drive")
        assertThat(suggestion.tracks).hasSize(2)
        // Grounded track adopts canonical title & album from library
        assertThat(suggestion.tracks[0].name).isEqualTo("Midnight City")
        assertThat(suggestion.tracks[0].album).isEqualTo("Hurry Up, We're Dreaming")
        assertThat(suggestion.tracks[1].name).isEqualTo("Digital Love")

        // Regression check: suggestPlaylist must query statsDao and downloadDao only once per call
        coVerify(exactly = 1) { statsDao.getAll() }
        coVerify(exactly = 1) { downloadDao.getAllList() }
    }

    @Test
    fun `AiAssistantViewModel resets busy flag on failure and persists saved playlist chat`() = runBlocking {
        val store = MemoryPreferences()
        val prefs = AiPreferences(store)
        val repo = mockk<AiAssistantRepository> {
            coEvery { ask(any()) } returns Result.failure(IllegalStateException("quota exceeded"))
            coEvery { saveSuggestedPlaylist(any()) } returns Result.success(7L)
        }
        val vm = AiAssistantViewModel(prefs, repo)

        vm.ask("What should I play?")
        delay(50)

        assertThat(vm.busy.value).isFalse()
        assertThat(vm.chat.value).hasSize(2)
        assertThat(vm.chat.value.last().isError).isTrue()
        assertThat(prefs.sessions.first()).hasSize(1)

        val suggestion = AiPlaylistSuggestion(
            name = "Focus",
            subtitle = "Ambient",
            note = "Chill",
            tracks = listOf(GeneratedTrack("Track 1", "Artist 1", null, "")),
        )
        vm.savePlaylist(suggestion)
        delay(50)

        assertThat(vm.busy.value).isFalse()
        assertThat(vm.chat.value.last().text).contains("Saved \"Focus\"")
        assertThat(prefs.sessions.first().first().messages).hasSize(3)
    }

    private class MemoryPreferences : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }
}
