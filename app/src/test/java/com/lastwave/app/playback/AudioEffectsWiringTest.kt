@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.lastwave.app.playback

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.Virtualizer
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.media3.common.C
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.local.EQ_BAND_FREQS_HZ
import com.lastwave.app.data.local.EQ_PREAMP_MAX_DB
import com.lastwave.app.data.local.EQ_PREAMP_MIN_DB
import com.lastwave.app.data.local.EqualizerPreferences
import com.lastwave.app.data.local.EqualizerSettings
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.playback.eq.ParametricEqNative
import io.mockk.mockk
import io.mockk.verify
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test

class AudioEffectsWiringTest {

    private class FakePreferencesDataStore : DataStore<Preferences> {
        private val mutex = Mutex()
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock {
                val updated = transform(state.value)
                state.value = updated
                updated
            }
    }

    private data class PublishCall(
        val enabled: Boolean,
        val preampDb: Float,
        val filters: List<ParametricEqNative.NativeFilter>,
    )

    private class RecordingEqPublisher : ParametricEqPublisher {
        override val isAvailable: Boolean = true
        val calls = mutableListOf<PublishCall>()
        override fun publish(enabled: Boolean, preampDb: Float, filters: List<ParametricEqNative.NativeFilter>) {
            calls += PublishCall(enabled, preampDb, filters)
        }
    }

    private class RecordingPlatformFxFactory : PlatformFxFactory {
        var bassCreates = 0
        var virtualizerCreates = 0
        val createdBass = mutableListOf<BassBoost>()
        val createdVirtualizer = mutableListOf<Virtualizer>()

        override fun createBassBoost(priority: Int, sessionId: Int): BassBoost {
            bassCreates++
            return mockk<BassBoost>(relaxed = true).also { createdBass += it }
        }

        override fun createVirtualizer(priority: Int, sessionId: Int): Virtualizer {
            virtualizerCreates++
            return mockk<Virtualizer>(relaxed = true).also { createdVirtualizer += it }
        }
    }

    private fun createEngine(
        scope: kotlinx.coroutines.CoroutineScope,
    ): Triple<AudioEffectsEngine, EqualizerPreferences, Pair<RecordingEqPublisher, RecordingPlatformFxFactory>> {
        val eqPrefs = EqualizerPreferences(FakePreferencesDataStore())
        val settingsPrefs = SettingsPreferences(FakePreferencesDataStore(), mockk<Context>(relaxed = true))
        val publisher = RecordingEqPublisher()
        val fxFactory = RecordingPlatformFxFactory()
        val engine = AudioEffectsEngine(
            equalizerPreferences = eqPrefs,
            settingsPreferences = settingsPrefs,
            applicationScope = scope,
            loudnessPrefs = null,
        ).apply {
            eqPublisher = publisher
            platformFxFactory = fxFactory
        }
        return Triple(engine, eqPrefs, publisher to fxFactory)
    }

    @Test
    fun standardNativePlaybackNeverPublishesGraphicEqOrClobbersAutoEq() = runTest {
        val (engine, eqPrefs, deps) = createEngine(backgroundScope)
        val (publisher, _) = deps

        // Simulate standard native playback: fallbackRequired = false, directRoute = false.
        val gains = List(EQ_BAND_FREQS_HZ.size) { 4.0f }
        eqPrefs.setEnabled(true)
        eqPrefs.setBandGain(0, 5.0f)
        eqPrefs.setEqPreampDb(-3.0f)
        eqPrefs.setEnabled(false)

        // Synchronously drive publishMusicoletEq and previewMusicoletEq as well.
        val settings = EqualizerSettings(enabled = true, gainsDb = gains, eqPreampDb = -2.0f)
        engine.publishMusicoletEq(settings)
        engine.previewMusicoletEq(true, gains.toFloatArray())
        engine.publishMusicoletEq(settings.copy(enabled = false))

        assertThat(engine.shouldPublishGraphicEqToParametric()).isFalse()
        assertThat(publisher.calls).isEmpty()
    }

    @Test
    fun platformBassBoostAndVirtualizerOnlyAttachWhenFallbackRequired() = runTest {
        val (engine, eqPrefs, deps) = createEngine(backgroundScope)
        val (_, fxFactory) = deps

        eqPrefs.setBassBoost(enabled = true, strengthPercent = 80)
        eqPrefs.setVirtualizer(enabled = true, strengthPercent = 70)
        // Wait in wall-clock time for background Dispatchers.Default collector to ingest settings.
        withContext(Dispatchers.Default) {
            withTimeout(2_000) {
                while (!engine.currentEqualizerSettingsForTest().let { it.bassEnabled && it.virtualizerEnabled }) {
                    kotlinx.coroutines.delay(5)
                }
            }
        }
        engine.attach(123)
        engine.setFallbackRequired(true)
        engine.applyNowForTest()
        assertThat(fxFactory.bassCreates).isEqualTo(1)
        assertThat(fxFactory.virtualizerCreates).isEqualTo(1)
        verify { fxFactory.createdBass.single().setStrength(800.toShort()) }
        verify { fxFactory.createdVirtualizer.single().setStrength(700.toShort()) }

        // Flip fallbackRequired = false (standard native playback) -> must release and never re-create.
        val bassBefore = fxFactory.bassCreates
        val virtBefore = fxFactory.virtualizerCreates
        engine.setFallbackRequired(false)
        engine.applyNowForTest()
        verify { fxFactory.createdBass.single().release() }
        verify { fxFactory.createdVirtualizer.single().release() }

        // Re-applying with fallbackRequired = false never creates platform effects.
        engine.attach(456)
        engine.applyNowForTest()
        assertThat(fxFactory.bassCreates).isEqualTo(bassBefore)
        assertThat(fxFactory.virtualizerCreates).isEqualTo(virtBefore)

        // Even with fallbackRequired = true, Bit-Perfect suppresses platform effects.
        engine.setBitPerfectActive(true)
        engine.setFallbackRequired(true)
        engine.applyNowForTest()
        assertThat(fxFactory.bassCreates).isEqualTo(bassBefore)
        assertThat(fxFactory.virtualizerCreates).isEqualTo(virtBefore)
    }

    @Test
    fun directRoutePublishesGraphicEqOnlyWhenNonBitPerfectAndCleansUpOnce() = runTest {
        val (engine, eqPrefs, deps) = createEngine(backgroundScope)
        val (publisher, _) = deps

        eqPrefs.setBandGain(2, 4.0f)
        eqPrefs.setEqPreampDb(-2.5f)
        eqPrefs.setEnabled(true)
        withContext(Dispatchers.Default) {
            withTimeout(2_000) {
                while (!engine.currentEqualizerSettingsForTest().let {
                        it.enabled && it.gainsDb[2] == 4.0f && it.eqPreampDb == -2.5f
                    }
                ) {
                    kotlinx.coroutines.delay(5)
                }
            }
        }
        val settings = engine.currentEqualizerSettingsForTest()

        // Direct route active & non-bit-perfect -> publishes 15-band EQ + eqPreampDb.
        engine.setDirectRouteEqActive(true)
        assertThat(publisher.calls).hasSize(1)
        assertThat(publisher.calls.last().enabled).isTrue()
        assertThat(publisher.calls.last().filters).hasSize(15)
        assertThat(publisher.calls.last().preampDb).isWithin(0.01f).of(-3.5f) // -2.5 + (-4*0.25)

        // Live preview works on direct route.
        engine.previewMusicoletEq(true, FloatArray(15) { 2.0f })
        assertThat(publisher.calls).hasSize(2)
        assertThat(publisher.calls.last().enabled).isTrue()

        // Converting USB route (directRouteEqActive = false, usbExclusiveActive = true) must NOT publish.
        engine.setUsbExclusiveActive(true)
        engine.setDirectRouteEqActive(false)
        assertThat(engine.shouldPublishGraphicEqToParametric()).isFalse()
        assertThat(publisher.calls).hasSize(3)
        assertThat(publisher.calls.last().enabled).isFalse()

        // Subsequent updates while not owning ParametricEq must NOT call publish again (preserves AutoEQ).
        engine.publishMusicoletEq(settings)
        assertThat(publisher.calls).hasSize(3)

        // Bit-Perfect suppresses even if directRouteEqActive = true.
        engine.setDirectRouteEqActive(true)
        assertThat(publisher.calls).hasSize(4)
        engine.setBitPerfectActive(true)
        assertThat(engine.shouldPublishGraphicEqToParametric()).isFalse()
        assertThat(publisher.calls).hasSize(5)
        assertThat(publisher.calls.last().enabled).isFalse()
    }

    @Test
    fun equalizerPreferencesEqPreampDbClampsAndPersistsPerDevice() = runTest {
        val prefs = EqualizerPreferences(FakePreferencesDataStore())

        prefs.setEqPreampDb(-25f)
        assertThat(prefs.settings.first().eqPreampDb).isEqualTo(EQ_PREAMP_MIN_DB)

        prefs.setEqPreampDb(20f)
        assertThat(prefs.settings.first().eqPreampDb).isEqualTo(EQ_PREAMP_MAX_DB)

        prefs.setEqPreampDb(Float.NaN)
        assertThat(prefs.settings.first().eqPreampDb).isEqualTo(0f)

        // Per-device slot persistence preserves distinct eqPreampDb per output.
        prefs.onDeviceChanged("usb_dac")
        prefs.setEqPreampDb(-4.5f)
        prefs.onDeviceChanged("bt_buds")
        prefs.setEqPreampDb(1.5f)
        assertThat(prefs.settings.first().eqPreampDb).isWithin(1e-5f).of(1.5f)

        prefs.onDeviceChanged("usb_dac")
        assertThat(prefs.settings.first().eqPreampDb).isWithin(1e-5f).of(-4.5f)
    }

    @Test
    fun nativeProcessingAudioSinkScalePcmUsesRoundingAndTpdfDither() {
        val sink = NativeProcessingAudioSink(
            enhancedDelegate = mockk(relaxed = true),
            fallbackDelegate = mockk(relaxed = true),
            processor = mockk(relaxed = true),
        )

        // 16-bit odd values scaled by 0.5 -> check TPDF dither eliminates systematic bias across 2000 identical samples.
        val count = 2000
        val buf16 = ByteBuffer.allocateDirect(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            buf16.putShort(101) // exact scaled value is 50.5 LSB
        }
        buf16.flip()
        sink.scalePcmInPlace(buf16, 0, buf16.limit(), C.ENCODING_PCM_16BIT, 0.5f)
        val out16 = IntArray(count) { i -> buf16.getShort(i * 2).toInt() }
        val mean16 = out16.average()
        val unique16 = out16.toSet()
        // TPDF dither on 50.5 spans {49, 50, 51, 52} and has unbiased mean ~50.5.
        assertThat(mean16).isWithin(0.08).of(50.5)
        assertThat(unique16.size).isAtLeast(2)

        // 24-bit odd negative value scaled by 0.5 (exact -100.5) -> zero negative truncation bias!
        val buf24 = ByteBuffer.allocateDirect(count * 3).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val s24 = -201
            buf24.put(s24.toByte())
            buf24.put((s24 shr 8).toByte())
            buf24.put((s24 shr 16).toByte())
        }
        buf24.flip()
        sink.scalePcmInPlace(buf24, 0, buf24.limit(), C.ENCODING_PCM_24BIT, 0.5f)
        var sum24 = 0.0
        for (i in 0 until count) {
            val b0 = buf24.get(i * 3).toInt() and 0xFF
            val b1 = buf24.get(i * 3 + 1).toInt() and 0xFF
            val b2 = buf24.get(i * 3 + 2).toInt()
            val v = b0 or (b1 shl 8) or (b2 shl 16)
            sum24 += v
        }
        assertThat(sum24 / count).isWithin(0.08).of(-100.5)

        // Verify nextTpdfDither range & variance (~1/6 = 0.1667 LSB^2).
        val ditherSamples = DoubleArray(10_000) { sink.nextTpdfDither() }
        for (d in ditherSamples) {
            assertThat(abs(d)).isLessThan(1.0)
        }
        val ditherMean = ditherSamples.average()
        val ditherVar = ditherSamples.sumOf { (it - ditherMean) * (it - ditherMean) } / ditherSamples.size
        assertThat(abs(ditherMean)).isLessThan(0.03)
        assertThat(ditherVar).isWithin(0.03).of(1.0 / 6.0)
    }
}
