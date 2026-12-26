package com.lastwave.app.data.jam

import android.app.Application
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.local.MiscSettings
import com.lastwave.app.data.local.SettingsPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class JamRepositoryTest {

    private fun fakeSettingsPrefs(url: String = JamRepository.DEFAULT_JAM_SERVER_WS): SettingsPreferences {
        val flow = MutableStateFlow(MiscSettings(jamServerUrl = url))
        return mockk { every { settings } returns flow }
    }

    @Test
    fun `parseJamCode handles bare codes invite links query params and whitespace`() {
        assertThat(parseJamCode("abc123")).isEqualTo("ABC123")
        assertThat(parseJamCode("  xyz789  ")).isEqualTo("XYZ789")
        assertThat(parseJamCode("https://mdsarimsd-ui.github.io/nexora-jam/?code=room42&utm=share#top"))
            .isEqualTo("ROOM42")
        assertThat(parseJamCode("lastwave://jam?code=hello9#frag")).isEqualTo("HELLO9")
        assertThat(parseJamCode("   ")).isEmpty()
    }

    @Test
    fun `fetchRoomCounts parses response and propagates CancellationException instead of swallowing it`() = runBlocking {
        val okHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val body = """{"rooms":[{"code":"INDIA","name":"India","participants":14},{"code":"WORLD","name":"World","participants":7}]}"""
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val repo = JamRepository(okHttp, fakeSettingsPrefs("wss://jam.example.org/ws"))

        assertThat(repo.fetchRoomCounts()).containsExactly("INDIA", 14, "WORLD", 7)

        lateinit var job: kotlinx.coroutines.Job
        val slowHttp = OkHttpClient.Builder()
            .addInterceptor {
                job.cancel()
                throw java.io.IOException("socket closed on cancel")
            }
            .build()
        val slowRepo = JamRepository(slowHttp, fakeSettingsPrefs("wss://jam.example.org/ws"))
        var caught: Throwable? = null
        job = launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                slowRepo.fetchRoomCounts()
            } catch (t: Throwable) {
                caught = t
            }
        }
        job.start()
        job.join()
        assertThat(caught).isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `stale WebSocket callbacks cannot hijack or close a newer reconnect session`() {
        val sockets = mutableListOf<WebSocket>()
        val listeners = mutableListOf<WebSocketListener>()
        val client = mockk<OkHttpClient> {
            every { newWebSocket(any(), any()) } answers {
                val listener = secondArg<WebSocketListener>()
                val ws = mockk<WebSocket>(relaxed = true) {
                    every { send(any<String>()) } returns true
                }
                sockets += ws
                listeners += listener
                ws
            }
        }
        val repo = JamRepository(client, fakeSettingsPrefs("wss://jam.example.org/ws"))

        repo.joinRoom("FIRST1", "Alice")
        assertThat(sockets).hasSize(1)
        assertThat(repo.sessionState.value).isEqualTo(JamSessionState.Connecting("FIRST1"))

        // Reconnect before first socket finishes opening/closing
        repo.joinRoom("SECND2", "Bob")
        assertThat(sockets).hasSize(2)
        verify(exactly = 1) { sockets[0].close(1000, "Normal closure") }
        assertThat(repo.sessionState.value).isEqualTo(JamSessionState.Connecting("SECND2"))

        val dummyResp = Response.Builder()
            .request(Request.Builder().url("https://jam.example.org/ws").build())
            .protocol(Protocol.HTTP_1_1)
            .code(101)
            .message("Switching Protocols")
            .build()

        // Stale socket events arriving late must be ignored completely
        listeners[0].onOpen(sockets[0], dummyResp)
        listeners[0].onMessage(sockets[0], """{"type":"room_created","payload":{"room_code":"FIRST1","user_id":"u1","name":"Alice"}}""")
        listeners[0].onFailure(sockets[0], RuntimeException("stale failure"), null)
        listeners[0].onClosed(sockets[0], 1000, "stale close")

        verify(exactly = 0) { sockets[0].send(any<String>()) }
        assertThat(repo.sessionState.value).isEqualTo(JamSessionState.Connecting("SECND2"))

        // Active second socket runs its own pending join action and updates session cleanly
        listeners[1].onOpen(sockets[1], dummyResp)
        verify(exactly = 1) { sockets[1].send(match<String> { it.contains("\"SECND2\"") && it.contains("\"Bob\"") }) }

        listeners[1].onMessage(
            sockets[1],
            """{"type":"room_created","payload":{"room_code":"SECND2","user_id":"u2","name":"Bob","room_mode":"collaborative"}}""",
        )
        val active = repo.sessionState.value as JamSessionState.Active
        assertThat(active.roomCode).isEqualTo("SECND2")
        assertThat(active.displayName).isEqualTo("Bob")

        // Malformed incoming frame does not tear down active room
        listeners[1].onMessage(sockets[1], "{broken-json-chat-secret")
        assertThat(repo.sessionState.value).isInstanceOf(JamSessionState.Active::class.java)

        repo.leaveRoom()
        verify(exactly = 1) { sockets[1].close(1000, "Normal closure") }
        assertThat(repo.sessionState.value).isEqualTo(JamSessionState.Disconnected)
    }
}
