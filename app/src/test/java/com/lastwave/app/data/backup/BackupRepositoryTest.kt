package com.lastwave.app.data.backup

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.local.db.RecommendationExclusionDao
import com.lastwave.app.data.local.db.RecommendationExclusionEntity
import com.lastwave.app.data.local.db.SavedPlaylistDao
import com.lastwave.app.data.local.db.SavedPlaylistEntity
import com.lastwave.app.data.playlist.PlaylistPublicMirror
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class BackupRepositoryTest {

    @Test
    fun `buildBackup omits AI keys chats cookies Spotify tokens and suffix secrets while preserving non-secret settings`() = runBlocking {
        val store = MemoryPreferences()
        store.edit { prefs ->
            prefs[stringPreferencesKey("lw_aiApiKey")] = "AIzaSySecretKey12345"
            prefs[stringPreferencesKey("lw_aiSessions")] = "[{\"id\":\"s1\",\"title\":\"debug log\"}]"
            prefs[stringPreferencesKey("spotify_sp_dc")] = "sp_dc_secret"
            prefs[stringPreferencesKey("spotify_personal_token")] = "personal_tok"
            prefs[stringPreferencesKey("spotify_client_token")] = "client_tok"
            prefs[stringPreferencesKey("ytm_cookies")] = "{\"SAPISID\":\"secret\"}"
            prefs[stringPreferencesKey("partner_token")] = "t1"
            prefs[stringPreferencesKey("webhook_secret")] = "s1"
            prefs[stringPreferencesKey("proxy_password")] = "p1"
            prefs[stringPreferencesKey("custom_api_key")] = "k1"
            prefs[stringPreferencesKey("raw_cookie")] = "c1"

            prefs[booleanPreferencesKey("lw_aiEnabled")] = true
            prefs[stringPreferencesKey("lw_aiModel")] = "gemini-3.8-flash"
            prefs[floatPreferencesKey("lw_app_volume")] = 0.75f
            prefs[booleanPreferencesKey("lw_dynamic_now_playing")] = true
        }

        val repo = BackupRepository(
            context = RuntimeEnvironment.getApplication(),
            dataStore = store,
            playlistDao = mockk(relaxUnitFun = true) { coEvery { getAll() } returns emptyList() },
            recommendationExclusionDao = mockk(relaxUnitFun = true) { coEvery { getAll() } returns emptyList() },
            playlistPublicMirror = mockk { coEvery { writeFromDatabase() } returns Result.success(Unit) },
        )

        val backupJson = repo.buildBackup("5.7.38")
        val decoded = Json.decodeFromString<BackupFile>(backupJson)

        assertThat(decoded.prefs.strings).containsExactly(
            "lw_aiModel",
            "gemini-3.8-flash",
        )
        assertThat(decoded.prefs.booleans).containsEntry("lw_aiEnabled", true)
        assertThat(decoded.prefs.booleans).containsEntry("lw_dynamic_now_playing", true)
        assertThat(decoded.prefs.floats).containsEntry("lw_app_volume", 0.75f)
        assertThat(backupJson).doesNotContain("AIzaSySecretKey12345")
        assertThat(backupJson).doesNotContain("sp_dc_secret")
        assertThat(backupJson).doesNotContain("SAPISID")
    }

    @Test
    fun `restore preserves device AI and media secrets when importing redacted backup`() = runBlocking {
        val destination = MemoryPreferences()
        destination.edit { prefs ->
            prefs[stringPreferencesKey("lw_aiApiKey")] = "device-gemini-key"
            prefs[stringPreferencesKey("lw_aiSessions")] = "[{\"id\":\"local\"}]"
            prefs[stringPreferencesKey("spotify_sp_dc")] = "device-sp-dc"
            prefs[stringPreferencesKey("ytm_cookies")] = "{\"SAPISID\":\"device\"}"
            prefs[stringPreferencesKey("lw_aiModel")] = "old-model"
        }

        val incoming = BackupFile(
            createdAt = 2_000L,
            appVersion = "5.7.38",
            prefs = BackupPrefsSnapshot(
                strings = mapOf("lw_aiModel" to "gemini-3.8-flash"),
                booleans = mapOf("lw_aiEnabled" to true),
            ),
            playlists = emptyList(),
        )
        val repo = BackupRepository(
            context = RuntimeEnvironment.getApplication(),
            dataStore = destination,
            playlistDao = mockk(relaxUnitFun = true) { coEvery { getAll() } returns emptyList() },
            recommendationExclusionDao = mockk(relaxUnitFun = true) { coEvery { getAll() } returns emptyList() },
            playlistPublicMirror = mockk { coEvery { writeFromDatabase() } returns Result.success(Unit) },
        )

        val result = repo.restore(Json { encodeDefaults = true }.encodeToString(incoming), preserveSignedInSession = false)

        assertThat(result).isEqualTo(RestoreResult.Success(0, 0))
        val prefs = destination.data.first()
        assertThat(prefs[stringPreferencesKey("lw_aiApiKey")]).isEqualTo("device-gemini-key")
        assertThat(prefs[stringPreferencesKey("lw_aiSessions")]).isEqualTo("[{\"id\":\"local\"}]")
        assertThat(prefs[stringPreferencesKey("spotify_sp_dc")]).isEqualTo("device-sp-dc")
        assertThat(prefs[stringPreferencesKey("ytm_cookies")]).isEqualTo("{\"SAPISID\":\"device\"}")
        assertThat(prefs[stringPreferencesKey("lw_aiModel")]).isEqualTo("gemini-3.8-flash")
        assertThat(prefs[booleanPreferencesKey("lw_aiEnabled")]).isTrue()
    }

    @Test
    fun `restore rolls back prefs playlists and exclusions when database apply fails`() = runBlocking {
        val store = MemoryPreferences()
        store.edit { prefs ->
            prefs[stringPreferencesKey("lw_theme")] = "midnight"
            prefs[stringPreferencesKey("lw_aiApiKey")] = "keep-secret"
        }
        val originalPlaylists = listOf(
            SavedPlaylistEntity(
                id = 1L,
                title = "Existing",
                subtitle = "Sub",
                mode = "custom",
                tracksJson = "[]",
                createdAtMillis = 100L,
            ),
        )
        val originalExclusions = listOf(
            RecommendationExclusionEntity(trackKey = "song|artist", excludedAtMillis = 200L),
        )
        val playlistDao = mockk<SavedPlaylistDao>(relaxUnitFun = true) {
            coEvery { getAll() } returns originalPlaylists
            coEvery { replaceAll(match { it.size == 1 && it[0].id == 99L }) } throws IllegalStateException("disk full")
        }
        val exclusionDao = mockk<RecommendationExclusionDao>(relaxUnitFun = true) {
            coEvery { getAll() } returns originalExclusions
        }
        val repo = BackupRepository(
            context = RuntimeEnvironment.getApplication(),
            dataStore = store,
            playlistDao = playlistDao,
            recommendationExclusionDao = exclusionDao,
            playlistPublicMirror = mockk(relaxed = true),
        )

        val incoming = BackupFile(
            createdAt = 3_000L,
            appVersion = "5.7.38",
            prefs = BackupPrefsSnapshot(strings = mapOf("lw_theme" to "ocean")),
            playlists = listOf(
                BackupPlaylistSnapshot(
                    id = 99L,
                    title = "Incoming",
                    subtitle = "",
                    mode = "custom",
                    tracksJson = "[]",
                    createdAtMillis = 500L,
                ),
            ),
        )
        val result = repo.restore(Json { encodeDefaults = true }.encodeToString(incoming))

        assertThat(result).isInstanceOf(RestoreResult.Failed::class.java)
        val rolledBack = store.data.first()
        assertThat(rolledBack[stringPreferencesKey("lw_theme")]).isEqualTo("midnight")
        assertThat(rolledBack[stringPreferencesKey("lw_aiApiKey")]).isEqualTo("keep-secret")
        coVerify { playlistDao.replaceAll(originalPlaylists) }
        coVerify { exclusionDao.upsertAll(originalExclusions) }
    }

    @Test
    fun `checkBackup validates schema version and type and repairs legacy int timestamps`() = runBlocking {
        val store = MemoryPreferences()
        val repo = BackupRepository(
            context = RuntimeEnvironment.getApplication(),
            dataStore = store,
            playlistDao = mockk(relaxUnitFun = true) { coEvery { getAll() } returns emptyList() },
            recommendationExclusionDao = mockk(relaxUnitFun = true) { coEvery { getAll() } returns emptyList() },
            playlistPublicMirror = mockk { coEvery { writeFromDatabase() } returns Result.success(Unit) },
        )

        assertThat(repo.checkBackup("{not json")).isEqualTo(BackupCheck.Invalid)
        assertThat(
            repo.checkBackup(
                Json { encodeDefaults = true }.encodeToString(
                    BackupFile(schemaVersion = 99, createdAt = 1L, appVersion = "9.0", prefs = BackupPrefsSnapshot(), playlists = emptyList()),
                ),
            ),
        ).isEqualTo(BackupCheck.UnsupportedSchema)

        val legacyIntTimestamps = BackupFile(
            type = "lastwave-backup",
            schemaVersion = 7,
            createdAt = 1L,
            appVersion = "5.2.0",
            prefs = BackupPrefsSnapshot(integers = mapOf("ytm_connected_at" to 12345, "other_int" to 7)),
            playlists = emptyList(),
        )
        val encoded = Json { encodeDefaults = true }.encodeToString(legacyIntTimestamps)
        assertThat(repo.checkBackup(encoded)).isEqualTo(BackupCheck.Valid(0))
        assertThat(repo.restore(encoded)).isEqualTo(RestoreResult.Success(0, 0))
        assertThat(store.data.first()[longPreferencesKey("ytm_connected_at")]).isEqualTo(0L)
        assertThat(store.data.first()[intPreferencesKey("other_int")]).isEqualTo(7)
    }

    @Test
    fun `restore propagates CancellationException instead of turning cancellation into Failed`() = runBlocking {
        val store = MemoryPreferences()
        lateinit var restoreJob: kotlinx.coroutines.Job
        val playlistDao = mockk<SavedPlaylistDao>(relaxUnitFun = true) {
            coEvery { getAll() } returns emptyList()
            coEvery { replaceAll(any()) } coAnswers {
                restoreJob.cancel()
                throw CancellationException("cancelled")
            }
        }
        val repo = BackupRepository(
            context = RuntimeEnvironment.getApplication(),
            dataStore = store,
            playlistDao = playlistDao,
            recommendationExclusionDao = mockk(relaxUnitFun = true) { coEvery { getAll() } returns emptyList() },
            playlistPublicMirror = mockk(relaxed = true),
        )
        val json = Json { encodeDefaults = true }.encodeToString(
            BackupFile(createdAt = 1L, appVersion = "5.7.38", prefs = BackupPrefsSnapshot(), playlists = emptyList()),
        )

        var caughtCancellation = false
        restoreJob = launch(start = CoroutineStart.LAZY) {
            try {
                repo.restore(json)
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }
        restoreJob.start()
        restoreJob.join()
        assertThat(caughtCancellation).isTrue()
    }

    private class MemoryPreferences : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }
}
