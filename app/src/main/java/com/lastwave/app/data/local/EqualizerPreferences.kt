package com.lastwave.app.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** The 15 standard ISO 2/3-octave center frequencies (Hz) the equalizer's
 *  band sliders map onto. Low end is bass body, mid range carries vocals,
 *  the top end is air and sparkle. */
val EQ_BAND_FREQS_HZ = intArrayOf(25, 40, 63, 100, 160, 250, 400, 630, 1000, 1600, 2500, 4000, 6300, 10000, 16000)
const val EQ_MAX_GAIN_DB = 8f
const val EQ_PREAMP_MIN_DB = -12f
const val EQ_PREAMP_MAX_DB = 6f

/**
 * Gentle always-on listening-fatigue taming, applied to the final EQ curve
 * wherever it is pushed to a DSP. Long sessions make the 2-6 kHz presence
 * region and the 6-10 kHz sibilance range feel harsh and tiring (hearing is
 * most sensitive there, so even modest boosts wear the ear down fast), and
 * vocals sit right in the middle of it. A small fixed dip across those bands
 * keeps voices and treble smooth over hours without dulling the air.
 */
fun applyListeningComfort(gainsDb: FloatArray): FloatArray {
    val comfortDb = floatArrayOf(
        0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,   // 25 Hz .. 1 kHz: untouched
        -0.4f, -0.9f, -1.5f, -1.8f, -1.2f, -0.7f, // 1.6K, 2.5K, 4K, 6.3K, 10K, 16K
    )
    if (gainsDb.size != comfortDb.size) return gainsDb
    return FloatArray(gainsDb.size) { index ->
        val gain = gainsDb[index]
        if (!gain.isFinite()) 0f
        else {
            // Treble bands ride an extra taming slope: harshness grows with
            // how far a band is pushed, so a +6 dB lift carries about 0.6 dB
            // more comfort dip than a gentle nudge. Bass and mids are untouched.
            val boostScaled = if (index >= 9) -gain.coerceAtLeast(0f) * 0.10f else 0f
            (gain + comfortDb[index] + boostScaled).coerceIn(-EQ_MAX_GAIN_DB, EQ_MAX_GAIN_DB)
        }
    }
}

/** Compact frequency label under each band slider ("63", "1K", "16K"...). */
fun eqBandLabel(hz: Int): String = if (hz >= 1000) "${hz / 1000}K" else "$hz"

data class EqPreset(
    val name: String,
    /** Gain in dB per band, same order as [EQ_BAND_FREQS_HZ]. */
    val gainsDb: List<Float>,
)

/**
 * Curated, listening-tested 15-band curves. Values are deliberately kept in
 * the ±8 dB range — beyond that Android's audio fx chain starts clipping and
 * smearing transients, so these are the strongest settings that still sound
 * clean at high volume.
 */
object EqualizerPresets {
    const val CUSTOM_NAME = "Custom"

    val FLAT = EqPreset("Default", List(EQ_BAND_FREQS_HZ.size) { 0f })
    /**
     * Crystal-open audiophile reference curve for Studio Master Clarity.
     * Tight, controlled sub-bass depth, a deliberate low-mid dip that
     * removes congestion and mud, natural vocal body, strong presence lift
     * and a tall silky air shelf — the "window opened" spacious sound.
     */
    val STUDIO_MASTER = EqPreset(
        "Studio Master",
        listOf(
            2.6f, 2.8f, 2.2f, 0.6f, -1.8f,
            -2.6f, -1.2f, 0.0f, 1.2f, 2.4f,
            3.6f, 4.0f, 4.2f, 4.5f, 4.8f,
        ),
    )

    val ALL: List<EqPreset> = listOf(
        FLAT,
        STUDIO_MASTER,
        EqPreset("Acoustic", listOf(3.0f, 2.5f, 2.0f, 1.5f, 0.5f, 1.0f, 1.5f, 2.0f, 2.0f, 1.5f, 1.0f, 1.0f, 1.0f, 1.5f, 1.5f)),
        EqPreset("Vocal Clarity", listOf(-1.5f, -1.0f, -0.5f, 0f, 0.5f, 1.0f, 2.0f, 3.0f, 3.5f, 3.0f, 2.5f, 2.0f, 1.5f, 1.5f, 1.0f)),
        EqPreset("Classical", listOf(3.0f, 2.5f, 2.0f, 1.5f, 0.5f, 0f, 0f, 0f, 0.5f, 1.0f, 1.5f, 2.0f, 2.5f, 3.0f, 3.0f)),
        EqPreset("Jazz", listOf(2.5f, 2.0f, 1.5f, 1.0f, 0f, -0.5f, 0f, 0.5f, 1.0f, 1.5f, 2.0f, 2.0f, 2.5f, 2.5f, 2.5f)),
        EqPreset("Rock", listOf(4.0f, 3.5f, 3.0f, 1.5f, 0f, -1.0f, -1.0f, -0.5f, 0.5f, 1.5f, 2.5f, 3.0f, 3.5f, 4.0f, 4.0f)),
        EqPreset("Pop", listOf(-1.0f, -0.5f, 0.0f, 1.0f, 1.5f, 2.0f, 2.0f, 1.5f, 1.0f, 0.5f, 0.5f, 1.0f, 1.5f, 2.0f, 2.5f)),
        EqPreset("Treble Air", listOf(0f, 0f, 0f, -0.5f, -0.5f, -0.5f, 0f, 0.5f, 1.0f, 1.5f, 2.0f, 3.0f, 3.5f, 4.5f, 5.0f)),
        EqPreset("Deep Bass Clean", listOf(5.0f, 4.5f, 3.5f, 2.5f, 1.0f, 0f, -0.5f, -0.5f, 0f, 0f, 0f, 0f, 0.5f, 0.5f, 0.5f)),
        EqPreset("Electronic", listOf(4.5f, 4.0f, 3.0f, 2.0f, 0.5f, -0.5f, 0f, 1.0f, 2.0f, 2.5f, 2.5f, 2.5f, 3.0f, 3.5f, 4.0f)),
        EqPreset("R&B", listOf(5.0f, 4.5f, 3.5f, 2.0f, 1.0f, -0.5f, -1.0f, -0.5f, 0.5f, 1.5f, 2.0f, 2.5f, 3.0f, 3.0f, 3.0f)),
        // The classic Musicolet/Android preset family, mapped onto the 15 bands.
        EqPreset("Normal", listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
        EqPreset("Dance", listOf(6.0f, 5.5f, 4.5f, 3.0f, 1.5f, 0.5f, 0f, -0.5f, 0f, 1.0f, 2.0f, 3.5f, 4.5f, 5.5f, 6.0f)),
        EqPreset("Folk", listOf(2.5f, 2.0f, 1.5f, 1.0f, 0.5f, 0f, 0.5f, 1.5f, 2.0f, 2.0f, 1.5f, 1.0f, 1.0f, 1.5f, 2.0f)),
        EqPreset("Heavy Metal", listOf(5.0f, 4.5f, 3.5f, 2.5f, 1.5f, 0.5f, -0.5f, -1.0f, -0.5f, 0.5f, 2.0f, 3.5f, 4.5f, 5.0f, 5.0f)),
        EqPreset("Hip Hop", listOf(7.0f, 6.5f, 5.5f, 4.0f, 2.5f, 1.0f, 0f, 0f, 0f, 0f, 0.5f, 1.0f, 1.5f, 2.0f, 2.5f)),
        EqPreset("Bass and Treble", listOf(6.0f, 6.0f, 5.0f, 4.0f, 2.0f, 0.0f, -1.0f, -2.0f, -1.0f, 0.0f, 1.0f, 3.0f, 4.0f, 5.0f, 5.0f)),
        EqPreset("Classic", listOf(4.0f, 4.0f, 3.0f, 2.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 2.0f, 2.0f, 3.0f, 3.0f)),
        EqPreset("Full Bass", listOf(7.0f, 7.0f, 6.0f, 5.0f, 4.0f, 2.0f, 0.0f, -1.0f, -2.0f, -2.0f, -2.0f, -2.0f, -2.0f, -1.0f, -1.0f)),
        EqPreset("Full Mids", listOf(-4.0f, -4.0f, -3.0f, -2.0f, -1.0f, 0.0f, 2.0f, 3.0f, 4.0f, 4.0f, 3.0f, 2.0f, 1.0f, 0.0f, -2.0f)),
        EqPreset("Full Treble", listOf(-2.0f, -2.0f, -1.0f, -1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 6.0f, 6.0f)),
        EqPreset("Live", listOf(3.0f, 3.0f, 2.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 2.0f, 3.0f, 4.0f, 4.0f)),
        EqPreset("No Bass", listOf(-8.0f, -8.0f, -7.0f, -6.0f, -4.0f, -2.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f)),
        EqPreset("No Mids", listOf(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -4.0f, -6.0f, -8.0f, -8.0f, -6.0f, -4.0f, 0.0f, 0.0f, 0.0f, 0.0f)),
        EqPreset("No Treble", listOf(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -2.0f, -4.0f, -6.0f, -8.0f, -8.0f)),
        EqPreset("Reduced Bass", listOf(-4.0f, -4.0f, -3.0f, -2.0f, -1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f)),
        EqPreset("Reduced Mids", listOf(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -2.0f, -3.0f, -4.0f, -4.0f, -3.0f, -2.0f, 0.0f, 0.0f, 0.0f, 0.0f)),
        EqPreset("Reduced Treble", listOf(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, -2.0f, -3.0f, -4.0f, -4.0f)),
        EqPreset("Speaker", listOf(2.0f, 2.0f, 2.0f, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f)),
    )

    fun byName(name: String): EqPreset? = ALL.firstOrNull { it.name.equals(name, ignoreCase = true) }
}

data class EqualizerSettings(
    val enabled: Boolean = false,
    val presetName: String = EqualizerPresets.FLAT.name,
    /** Per-band gain in dB, index-aligned with [EQ_BAND_FREQS_HZ]. */
    val gainsDb: List<Float> = EqualizerPresets.FLAT.gainsDb,
    /** The listener's own named presets (at most [MAX_USER_EQ_PRESETS]), shared by every output. */
    val userPresets: List<EqPreset> = emptyList(),
    /** Musicolet-style bass boost, on/off with 0-100 strength. */
    val bassEnabled: Boolean = false,
    val bassStrength: Int = 0,
    /** Musicolet-style 3D surround (virtualizer), on/off with 0-100 strength. */
    val virtualizerEnabled: Boolean = false,
    val virtualizerStrength: Int = 0,
    /** Dedicated graphic-EQ preamp in dB (-12..+6 dB), independent of LoudnessMode. */
    val eqPreampDb: Float = 0f,
) {
    fun isUserPreset(name: String): Boolean = userPresets.any { it.name.equals(name, ignoreCase = true) }
}

const val MAX_USER_EQ_PRESETS = 20
const val MAX_EQ_PRESET_NAME_LENGTH = 30

/** Why a preset name was refused, or null when it can be used. */
fun eqPresetNameProblem(name: String, settings: EqualizerSettings, renaming: String? = null): String? {
    val clean = cleanEqPresetName(name)
    return when {
        clean.isEmpty() -> "Enter a name"
        clean.length > MAX_EQ_PRESET_NAME_LENGTH -> "Keep it under $MAX_EQ_PRESET_NAME_LENGTH characters"
        clean.equals(EqualizerPresets.CUSTOM_NAME, ignoreCase = true) ||
            EqualizerPresets.byName(clean) != null -> "That name belongs to a built-in preset"
        settings.userPresets.any {
            it.name.equals(clean, ignoreCase = true) && !it.name.equals(renaming, ignoreCase = true)
        } -> "You already have a preset with that name"
        else -> null
    }
}

/** Names are stored one per line, tab-separated from their gains. */
fun cleanEqPresetName(name: String): String = name.replace(Regex("[\\t\\r\\n]"), " ").trim()

/** The next free "Custom N" name, for the save dialog's suggestion. */
fun nextEqPresetName(settings: EqualizerSettings): String =
    generateSequence(1) { it + 1 }
        .map { "Custom $it" }
        .first { candidate -> !settings.isUserPreset(candidate) }

@Singleton
class EqualizerPreferences @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    private object Keys {
        val ENABLED = booleanPreferencesKey("lw_eq_enabled")
        val PRESET_NAME = stringPreferencesKey("lw_eq_preset")
        val GAINS_DB = stringPreferencesKey("lw_eq_gains")
        /** "name\tg1,g2,...\n" per user preset, in the order they were created. */
        val USER_PRESETS = stringPreferencesKey("lw_eq_user_presets")
        /** Musicolet-style extras: bass boost and 3D surround (virtualizer). */
        val BASS_ENABLED = booleanPreferencesKey("lw_eq_bass_enabled")
        val BASS_STRENGTH = intPreferencesKey("lw_eq_bass_strength")
        val VIRTUALIZER_ENABLED = booleanPreferencesKey("lw_eq_virtualizer_enabled")
        val VIRTUALIZER_STRENGTH = intPreferencesKey("lw_eq_virtualizer_strength")
        val EQ_PREAMP_DB = floatPreferencesKey("lw_eq_preamp_db")
        /** The output device whose curve the global keys currently mirror. */
        val ACTIVE_DEVICE = stringPreferencesKey("lw_eq_active_device")
    }

    val settings: Flow<EqualizerSettings> = dataStore.data
        .recoverPreferences("EqualizerPreferences")
        .map { p ->
            val storedGains = decodeGains(p.readSafely(Keys.GAINS_DB))
            val userPresets = decodeUserPresets(p.readSafely(Keys.USER_PRESETS))
            // The stored name is trusted as-is: every writer of GAINS_DB also
            // updates PRESET_NAME (Custom on manual band edits), so the pair can't
            // drift apart. Unknown names fall back to Default.
            val resolvedName = p.readSafely(Keys.PRESET_NAME)
                ?.let { name ->
                    val known = name == EqualizerPresets.CUSTOM_NAME ||
                        EqualizerPresets.byName(name) != null ||
                        userPresets.any { it.name == name }
                    if (known) name else null
                }
                ?: EqualizerPresets.FLAT.name
            val gains = storedGains
                ?: EqualizerPresets.byName(resolvedName)?.gainsDb
                ?: userPresets.firstOrNull { it.name == resolvedName }?.gainsDb
                ?: EqualizerPresets.FLAT.gainsDb
            val rawPreamp = p.readSafely(Keys.EQ_PREAMP_DB) ?: 0f
            EqualizerSettings(
                enabled = p.readSafely(Keys.ENABLED) ?: false,
                presetName = resolvedName,
                gainsDb = gains,
                userPresets = userPresets,
                bassEnabled = p.readSafely(Keys.BASS_ENABLED) ?: false,
                bassStrength = (p.readSafely(Keys.BASS_STRENGTH) ?: 0).coerceIn(0, 100),
                virtualizerEnabled = p.readSafely(Keys.VIRTUALIZER_ENABLED) ?: false,
                virtualizerStrength = (p.readSafely(Keys.VIRTUALIZER_STRENGTH) ?: 0).coerceIn(0, 100),
                eqPreampDb = if (rawPreamp.isFinite()) rawPreamp.coerceIn(EQ_PREAMP_MIN_DB, EQ_PREAMP_MAX_DB) else 0f,
            )
        }

    suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.ENABLED] = enabled }
    }

    /** Sets the dedicated graphic-EQ preamp in dB (-12..+6 dB), independent of LoudnessMode. */
    suspend fun setEqPreampDb(db: Float) {
        val safeDb = if (db.isFinite()) db.coerceIn(EQ_PREAMP_MIN_DB, EQ_PREAMP_MAX_DB) else 0f
        dataStore.edit { it[Keys.EQ_PREAMP_DB] = safeDb }
    }

    /** Musicolet-style bass boost: on/off plus strength 0-100%. */
    suspend fun setBassBoost(enabled: Boolean, strengthPercent: Int) {
        dataStore.edit {
            it[Keys.BASS_ENABLED] = enabled
            it[Keys.BASS_STRENGTH] = strengthPercent.coerceIn(0, 100)
        }
    }

    /** Musicolet-style 3D surround (virtualizer): on/off plus strength 0-100%. */
    suspend fun setVirtualizer(enabled: Boolean, strengthPercent: Int) {
        dataStore.edit {
            it[Keys.VIRTUALIZER_ENABLED] = enabled
            it[Keys.VIRTUALIZER_STRENGTH] = strengthPercent.coerceIn(0, 100)
        }
    }

    suspend fun applyPreset(preset: EqPreset) {
        dataStore.edit {
            it[Keys.PRESET_NAME] = preset.name
            it[Keys.GAINS_DB] = encodeGains(preset.gainsDb)
            it[Keys.ENABLED] = true
        }
    }

    /**
     * A manual band edit. On one of the listener's own presets it is saved
     * straight into that preset; on a built-in one the curve becomes Custom.
     */
    suspend fun setBandGain(bandIndex: Int, gainDb: Float) {
        if (bandIndex !in EQ_BAND_FREQS_HZ.indices) return
        dataStore.edit {
            val current = decodeGains(it.readSafely(Keys.GAINS_DB)) ?: EqualizerPresets.FLAT.gainsDb
            val safeGain = if (gainDb.isFinite()) gainDb.coerceIn(-EQ_MAX_GAIN_DB, EQ_MAX_GAIN_DB) else 0f
            val next = current.toMutableList().also { list -> list[bandIndex] = safeGain }
            val activeName = it.readSafely(Keys.PRESET_NAME)
            val userPresets = decodeUserPresets(it.readSafely(Keys.USER_PRESETS))
            if (activeName != null && userPresets.any { preset -> preset.name == activeName }) {
                it[Keys.USER_PRESETS] = encodeUserPresets(
                    userPresets.map { preset -> if (preset.name == activeName) preset.copy(gainsDb = next) else preset },
                )
            } else {
                it[Keys.PRESET_NAME] = EqualizerPresets.CUSTOM_NAME
            }
            it[Keys.GAINS_DB] = encodeGains(next)
        }
    }

    /**
     * Saves the current curve as a new named preset and makes it active.
     * Returns false when the name is taken/invalid or the limit is reached.
     */
    suspend fun saveUserPreset(name: String): Boolean {
        var saved = false
        dataStore.edit {
            val clean = cleanEqPresetName(name)
            val userPresets = decodeUserPresets(it.readSafely(Keys.USER_PRESETS))
            val snapshot = EqualizerSettings(userPresets = userPresets)
            if (userPresets.size >= MAX_USER_EQ_PRESETS || eqPresetNameProblem(clean, snapshot) != null) return@edit
            val gains = decodeGains(it.readSafely(Keys.GAINS_DB)) ?: EqualizerPresets.FLAT.gainsDb
            it[Keys.USER_PRESETS] = encodeUserPresets(userPresets + EqPreset(clean, gains))
            it[Keys.PRESET_NAME] = clean
            it[Keys.GAINS_DB] = encodeGains(gains)
            saved = true
        }
        return saved
    }

    suspend fun renameUserPreset(oldName: String, newName: String): Boolean {
        var renamed = false
        dataStore.edit {
            val clean = cleanEqPresetName(newName)
            val userPresets = decodeUserPresets(it.readSafely(Keys.USER_PRESETS))
            if (userPresets.none { preset -> preset.name == oldName }) return@edit
            val snapshot = EqualizerSettings(userPresets = userPresets)
            if (eqPresetNameProblem(clean, snapshot, renaming = oldName) != null) return@edit
            it[Keys.USER_PRESETS] = encodeUserPresets(
                userPresets.map { preset -> if (preset.name == oldName) preset.copy(name = clean) else preset },
            )
            if (it.readSafely(Keys.PRESET_NAME) == oldName) it[Keys.PRESET_NAME] = clean
            renamed = true
        }
        return renamed
    }

    /** Deleting the active preset keeps its curve playing, as Custom. */
    suspend fun deleteUserPreset(name: String) {
        dataStore.edit {
            val userPresets = decodeUserPresets(it.readSafely(Keys.USER_PRESETS))
            it[Keys.USER_PRESETS] = encodeUserPresets(userPresets.filterNot { preset -> preset.name == name })
            if (it.readSafely(Keys.PRESET_NAME) == name) it[Keys.PRESET_NAME] = EqualizerPresets.CUSTOM_NAME
        }
    }

    suspend fun reset() {
        applyPreset(EqualizerPresets.FLAT)
    }

    // ---- Per-device EQ memory ----
    // Each output device (Bluetooth headset, USB DAC, wired headphones, the
    // speaker) remembers its own curve, the way Musicolet does. The global
    // Keys above always mirror the state currently in effect, so every
    // existing reader keeps working; switching devices swaps the snapshots.
    // User presets stay global and shared by every output.

    /**
     * Called whenever the active output changes. The curve in effect is
     * saved to the outgoing device's slot and the incoming device's saved
     * curve, if any, takes over. A device with no slot yet inherits the
     * current state; it is remembered the first time it is left.
     */
    suspend fun onDeviceChanged(deviceKey: String?) {
        val normalized = deviceKey?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        dataStore.edit { p ->
            val active = p.readSafely(Keys.ACTIVE_DEVICE)
            if (active == normalized) return@edit
            if (active != null) writeSlot(p, active, snapshotSlot(p))
            val incoming = normalized?.let { readSlot(p, it) }
            if (incoming != null) {
                p[Keys.ENABLED] = incoming.enabled
                incoming.presetName?.let { p[Keys.PRESET_NAME] = it } ?: p.remove(Keys.PRESET_NAME)
                p[Keys.GAINS_DB] = encodeGains(incoming.gainsDb)
                p[Keys.BASS_ENABLED] = incoming.bassEnabled
                p[Keys.BASS_STRENGTH] = incoming.bassStrength
                p[Keys.VIRTUALIZER_ENABLED] = incoming.virtualizerEnabled
                p[Keys.VIRTUALIZER_STRENGTH] = incoming.virtualizerStrength
                p[Keys.EQ_PREAMP_DB] = incoming.eqPreampDb
            }
            if (normalized == null) p.remove(Keys.ACTIVE_DEVICE) else p[Keys.ACTIVE_DEVICE] = normalized
        }
    }

    private data class EqSlot(
        val enabled: Boolean,
        val presetName: String?,
        val gainsDb: List<Float>,
        val bassEnabled: Boolean,
        val bassStrength: Int,
        val virtualizerEnabled: Boolean,
        val virtualizerStrength: Int,
        val eqPreampDb: Float = 0f,
    )

    private fun snapshotSlot(p: Preferences): EqSlot {
        val rawPreamp = p.readSafely(Keys.EQ_PREAMP_DB) ?: 0f
        return EqSlot(
            enabled = p.readSafely(Keys.ENABLED) ?: false,
            presetName = p.readSafely(Keys.PRESET_NAME),
            gainsDb = decodeGains(p.readSafely(Keys.GAINS_DB)) ?: EqualizerPresets.FLAT.gainsDb,
            bassEnabled = p.readSafely(Keys.BASS_ENABLED) ?: false,
            bassStrength = (p.readSafely(Keys.BASS_STRENGTH) ?: 0).coerceIn(0, 100),
            virtualizerEnabled = p.readSafely(Keys.VIRTUALIZER_ENABLED) ?: false,
            virtualizerStrength = (p.readSafely(Keys.VIRTUALIZER_STRENGTH) ?: 0).coerceIn(0, 100),
            eqPreampDb = if (rawPreamp.isFinite()) rawPreamp.coerceIn(EQ_PREAMP_MIN_DB, EQ_PREAMP_MAX_DB) else 0f,
        )
    }

    private fun readSlot(p: Preferences, deviceKey: String): EqSlot? =
        p.readSafely(slotStrKey(deviceKey, "gains"))?.let { raw ->
            val gains = decodeGains(raw) ?: return@let null
            val rawPreamp = p.readSafely(slotFloatKey(deviceKey, "preamp_db")) ?: 0f
            EqSlot(
                enabled = p.readSafely(slotBoolKey(deviceKey, "enabled")) == true,
                presetName = p.readSafely(slotStrKey(deviceKey, "preset")),
                gainsDb = gains,
                bassEnabled = p.readSafely(slotBoolKey(deviceKey, "bass_enabled")) == true,
                bassStrength = (p.readSafely(slotIntKey(deviceKey, "bass_strength")) ?: 0).coerceIn(0, 100),
                virtualizerEnabled = p.readSafely(slotBoolKey(deviceKey, "virt_enabled")) == true,
                virtualizerStrength = (p.readSafely(slotIntKey(deviceKey, "virt_strength")) ?: 0).coerceIn(0, 100),
                eqPreampDb = if (rawPreamp.isFinite()) rawPreamp.coerceIn(EQ_PREAMP_MIN_DB, EQ_PREAMP_MAX_DB) else 0f,
            )
        }

    private fun writeSlot(p: MutablePreferences, deviceKey: String, slot: EqSlot) {
        p[slotBoolKey(deviceKey, "enabled")] = slot.enabled
        slot.presetName?.let { p[slotStrKey(deviceKey, "preset")] = it } ?: p.remove(slotStrKey(deviceKey, "preset"))
        p[slotStrKey(deviceKey, "gains")] = encodeGains(slot.gainsDb)
        p[slotBoolKey(deviceKey, "bass_enabled")] = slot.bassEnabled
        p[slotIntKey(deviceKey, "bass_strength")] = slot.bassStrength
        p[slotBoolKey(deviceKey, "virt_enabled")] = slot.virtualizerEnabled
        p[slotIntKey(deviceKey, "virt_strength")] = slot.virtualizerStrength
        p[slotFloatKey(deviceKey, "preamp_db")] = slot.eqPreampDb
    }

    /** Device names carry odd characters: sanitize them into a stable key. */
    private fun slotKeyName(deviceKey: String, suffix: String): String {
        val safe = deviceKey.replace(Regex("[^a-z0-9._-]"), "_").take(48)
        return "lw_eq_dev:$safe:$suffix"
    }

    private fun slotStrKey(deviceKey: String, suffix: String) = stringPreferencesKey(slotKeyName(deviceKey, suffix))
    private fun slotBoolKey(deviceKey: String, suffix: String) = booleanPreferencesKey(slotKeyName(deviceKey, suffix))
    private fun slotIntKey(deviceKey: String, suffix: String) = intPreferencesKey(slotKeyName(deviceKey, suffix))
    private fun slotFloatKey(deviceKey: String, suffix: String) = floatPreferencesKey(slotKeyName(deviceKey, suffix))

    private fun encodeGains(gains: List<Float>): String =
        gains.joinToString(",") { gain ->
            "%.1f".format(java.util.Locale.ROOT, if (gain.isFinite()) gain.coerceIn(-EQ_MAX_GAIN_DB, EQ_MAX_GAIN_DB) else 0f)
        }

    private fun decodeGains(raw: String?): List<Float>? =
        raw?.split(',')?.mapNotNull(String::toFloatOrNull)
            ?.takeIf { it.size == EQ_BAND_FREQS_HZ.size }
            ?.map { gain -> if (gain.isFinite()) gain.coerceIn(-EQ_MAX_GAIN_DB, EQ_MAX_GAIN_DB) else 0f }

    private fun encodeUserPresets(presets: List<EqPreset>): String =
        presets.take(MAX_USER_EQ_PRESETS).joinToString("\n") { "${cleanEqPresetName(it.name)}\t${encodeGains(it.gainsDb)}" }

    /** Malformed lines are skipped, never allowed to drop the rest. */
    private fun decodeUserPresets(raw: String?): List<EqPreset> =
        raw.orEmpty().lineSequence()
            .mapNotNull { line ->
                val name = line.substringBefore('\t', missingDelimiterValue = "").trim()
                val gains = decodeGains(line.substringAfter('\t', missingDelimiterValue = ""))
                if (name.isEmpty() || gains == null) null else EqPreset(name, gains)
            }
            .distinctBy { it.name.lowercase() }
            .take(MAX_USER_EQ_PRESETS)
            .toList()
}
