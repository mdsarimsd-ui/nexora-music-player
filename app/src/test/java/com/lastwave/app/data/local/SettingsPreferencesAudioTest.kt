package com.lastwave.app.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.playback.ClarityPresets
import com.lastwave.app.playback.NativeAudioEngine
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SettingsPreferencesAudioTest {

    private class InMemoryPreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    @Test
    fun clarityAndCrossfeedPreferencesDefaultCleanlyAndPersistUpdates() = runTest {
        val prefs = SettingsPreferences(InMemoryPreferencesDataStore(), mockk<Context>(relaxed = true))

        val initial = prefs.settings.first()
        assertThat(initial.clarityPreset).isEqualTo(0)
        assertThat(initial.clarityAtmosBypass).isFalse()
        assertThat(initial.isHeadphoneCrossfeedEnabled).isFalse()

        prefs.setClarityPreset(2)
        prefs.setClarityAtmosBypass(true)
        prefs.setHeadphoneCrossfeedEnabled(true)

        val updated = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            kotlinx.coroutines.withTimeout(5_000L) {
                prefs.settings.first { it.clarityPreset == 2 && it.clarityAtmosBypass && it.isHeadphoneCrossfeedEnabled }
            }
        }
        assertThat(updated.clarityPreset).isEqualTo(2)
        assertThat(updated.clarityAtmosBypass).isTrue()
        assertThat(updated.isHeadphoneCrossfeedEnabled).isTrue()

        prefs.setHeadphoneCrossfeedEnabled(false)
        prefs.setClarityAtmosBypass(false)
        val reverted = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            kotlinx.coroutines.withTimeout(5_000L) {
                prefs.settings.first { !it.clarityAtmosBypass && !it.isHeadphoneCrossfeedEnabled }
            }
        }
        assertThat(reverted.clarityPreset).isEqualTo(2)
        assertThat(reverted.clarityAtmosBypass).isFalse()
        assertThat(reverted.isHeadphoneCrossfeedEnabled).isFalse()
    }

    @Test
    fun equalizerPreampAllowsFullNegativeToPositiveRangeAndClampsOutliers() = runTest {
        assertThat(EQ_PREAMP_MIN_DB).isEqualTo(-12f)
        assertThat(EQ_PREAMP_MAX_DB).isEqualTo(6f)

        val eqPrefs = EqualizerPreferences(InMemoryPreferencesDataStore())
        eqPrefs.setEqPreampDb(-12f)
        assertThat(eqPrefs.settings.first().eqPreampDb).isEqualTo(-12f)

        eqPrefs.setEqPreampDb(6f)
        assertThat(eqPrefs.settings.first().eqPreampDb).isEqualTo(6f)

        eqPrefs.setEqPreampDb(-30f)
        assertThat(eqPrefs.settings.first().eqPreampDb).isEqualTo(-12f)

        eqPrefs.setEqPreampDb(18f)
        assertThat(eqPrefs.settings.first().eqPreampDb).isEqualTo(6f)

        eqPrefs.setEqPreampDb(Float.NaN)
        assertThat(eqPrefs.settings.first().eqPreampDb).isEqualTo(0f)
    }

    @Test
    fun clarityPresetsAndNativeAudioEngineHandleJvmNoNativeSafely() = runTest {
        assertThat(ClarityPresets.fromIndex(-1).index).isEqualTo(0)
        assertThat(ClarityPresets.fromIndex(999).index).isEqualTo(0)
        assertThat(ClarityPresets.ALL.size).isAtLeast(3)

        val settingsPrefs = SettingsPreferences(InMemoryPreferencesDataStore(), mockk<Context>(relaxed = true))
        val eqPrefs = EqualizerPreferences(InMemoryPreferencesDataStore())
        val engine = NativeAudioEngine(
            settingsPreferences = settingsPrefs,
            equalizerPreferences = eqPrefs,
            applicationScope = TestScope(UnconfinedTestDispatcher(testScheduler)),
        )

        engine.setCrossfeedEnabled(true)
        engine.setCrossfeedSpatialBypass(true)
        engine.setClarityPreset(ClarityPresets.ALL[1])
        engine.setClarityAtmosBypass(true)
        engine.setEqualizerPreampDb(-6f)
        engine.close()
    }
}
