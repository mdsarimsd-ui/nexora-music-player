package com.lastwave.app.ui.settings

import androidx.compose.material3.HorizontalDivider

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Vibration
import com.lastwave.app.data.local.musicHapticsConfig
import com.lastwave.app.playback.haptics.MusicHapticsConfig
import com.lastwave.app.playback.haptics.MusicHapticsEngineMode
import com.lastwave.app.playback.haptics.MusicHapticsIntensity
import com.lastwave.app.playback.haptics.MusicHapticsMode
import com.lastwave.app.ui.player.QualityGlyphs
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.filled.FolderOpen
import com.lastwave.app.ui.jam.NexoraJamSheet
import com.lastwave.app.ui.jam.NexoraJamViewModel
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import com.lastwave.app.ui.common.HeaderActionIcon
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Shape
import kotlinx.coroutines.delay
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForwardIos
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import com.lastwave.app.util.BatteryOptimizationHelper
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Colorize
import androidx.compose.material.icons.filled.Contrast
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FilterTiltShift
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BubbleChart
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Waves
import com.lastwave.app.data.local.LyricsProvider
import com.lastwave.app.data.local.RecommendationSource
import com.lastwave.app.ui.player.LyricsOffsetDialog
import com.lastwave.app.ui.player.LyricsSizeDialog
import androidx.compose.material.icons.filled.FormatSize
import kotlin.math.roundToInt
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.SpeakerPhone
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.SmartDisplay
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.SwitchAccount
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FormatListBulleted
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.filled.Info
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.draw.blur
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.lastwave.app.data.local.AppLanguage
import com.lastwave.app.data.local.nativeDisplayName
import com.lastwave.app.data.lyrics.TRANSLATION_LANGUAGES
import com.lastwave.app.data.lyrics.translationLanguageName
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import java.util.Locale

import com.lastwave.app.ui.player.LocalMiniPlayerScrollClearance
import com.lastwave.app.R
import com.lastwave.app.data.local.AccentMode
import com.lastwave.app.data.local.ThemeMode
import com.lastwave.app.data.local.AppIcon
import com.lastwave.app.data.local.EQ_BAND_FREQS_HZ
import com.lastwave.app.data.local.EQ_MAX_GAIN_DB
import com.lastwave.app.data.local.EqualizerPresets
import com.lastwave.app.data.local.EqualizerSettings
import com.lastwave.app.playback.ClarityPresets
import com.lastwave.app.playback.LoudnessMode
import com.lastwave.app.data.local.eqBandLabel
import com.lastwave.app.ui.common.ConnectedButtonGroup
import com.lastwave.app.ui.common.ConnectedButtonItem
import com.lastwave.app.ui.common.ExpressiveHeader
import com.lastwave.app.ui.common.safeDrawingBottomPadding
import com.lastwave.app.ui.common.safeHorizontalContentPadding
import com.lastwave.app.ui.common.adaptiveContentWidth
import com.lastwave.app.ui.theme.ExpressivePillShape
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.DarkMode
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import com.lastwave.app.data.scrobbler.ExtraService
import com.lastwave.app.data.local.SeekbarStyle
import com.lastwave.app.data.local.CELLULAR_QUALITY_AUTO
import com.lastwave.app.ui.ai.AiAssistantSheet
import com.lastwave.app.ui.ai.AiEntryBus
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.QueuePlayNext
import androidx.compose.material.icons.filled.StayCurrentPortrait
import androidx.compose.material.icons.filled.Downloading
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.SurroundSound
import androidx.compose.material.icons.filled.LinearScale
import androidx.compose.material.icons.filled.ColorLens
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.Animation
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Block
import com.lastwave.app.ui.common.GlassHeaderLayout


internal data class AccentPreset(val name: String, val hex: String)
internal val ACCENT_PRESETS = listOf(
    AccentPreset("Crimson", "#E03030"),
    AccentPreset("Violet", "#7C4DFF"),
    AccentPreset("Ocean", "#2196C6"),
    AccentPreset("Sage", "#6B9E6B"),
    AccentPreset("Amber", "#E0A030"),
    AccentPreset("Rose", "#E0507A"),
)

@Composable
internal fun AccentPresetGrid(
    currentMode: AccentMode,
    selectedHex: String?,
    onPickPreset: (String) -> Unit,
    onPickMono: () -> Unit,
    onPickCustom: () -> Unit,
) {
    // A preset only reads as "selected" while the user is actually in
    // manual mode — Dynamic/Monochrome shouldn't light up whichever preset
    // happens to hex-match by coincidence.
    fun isPresetSelected(hex: String) =
        currentMode == AccentMode.MANUAL && selectedHex?.equals(hex, ignoreCase = true) == true
    val customSelected = currentMode == AccentMode.MANUAL &&
        selectedHex != null &&
        ACCENT_PRESETS.none { it.hex.equals(selectedHex, ignoreCase = true) }
    val monoSelected = currentMode == AccentMode.MONOCHROME

    // One unified 4-column tile grid — six color presets plus Mono and
    // Custom as tiles of their own, not a separate row of pill buttons.
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxWidth()) {
        ACCENT_PRESETS.take(4).forEach { preset ->
            ColorTile(
                label = preset.name,
                selected = isPresetSelected(preset.hex),
                modifier = Modifier.weight(1f),
                onClick = { onPickPreset(preset.hex) },
            ) {
                PaletteTilePreview(preset.hex)
            }
        }
    }
    Spacer(Modifier.height(14.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxWidth()) {
        ACCENT_PRESETS.drop(4).forEach { preset ->
            ColorTile(
                label = preset.name,
                selected = isPresetSelected(preset.hex),
                modifier = Modifier.weight(1f),
                onClick = { onPickPreset(preset.hex) },
            ) {
                PaletteTilePreview(preset.hex)
            }
        }
        ColorTile(
            label = "Mono",
            selected = monoSelected,
            modifier = Modifier.weight(1f),
            onClick = onPickMono,
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Contrast,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        ColorTile(
            label = stringResource(R.string.set_eq_custom),
            selected = customSelected,
            modifier = Modifier.weight(1f),
            onClick = onPickCustom,
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        androidx.compose.ui.graphics.Brush.sweepGradient(
                            listOf(Color(0xFFE03030), Color(0xFFE0A030), Color(0xFF6B9E6B), Color(0xFF2196C6), Color(0xFF7C4DFF), Color(0xFFE03030)),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Colorize,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

/**
 * Four coordinated Monet tones derived from one preset hex — Container (dark),
 * Base Accent (medium), Light Muted Tone, and Container Highlight — matching
 * the wallpaper / Material You palette engine. Order returned: [dark, medium, light, accent].
 */
internal fun accentShades(hex: String): List<Color> {
    val argb = runCatching {
        android.graphics.Color.parseColor(if (hex.startsWith("#")) hex else "#$hex")
    }.getOrDefault(0xFFE03030.toInt())
    val core = com.google.android.material.color.utilities.CorePalette.of(argb)
    return listOf(
        Color(core.a1.tone(24)), // dark container tone
        Color(core.a1.tone(45)), // medium tone
        Color(core.a1.tone(68)), // muted dark accent tone
        Color(core.a1.tone(85)), // highlight tone
    )
}

/**
 * Renders a preset's four shades as a 2x2 block grid filling the tile,
 * so selecting a preset previews its whole coordinated palette rather
 * than one flat color.
 */
@Composable
internal fun PaletteTilePreview(hex: String) {
    val shades = remember(hex) { accentShades(hex) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.weight(1f).fillMaxHeight().background(shades[0]))
            Box(Modifier.weight(1f).fillMaxHeight().background(shades[1]))
        }
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.weight(1f).fillMaxHeight().background(shades[2]))
            Box(Modifier.weight(1f).fillMaxHeight().background(shades[3]))
        }
    }
}


/**
 * One expressive accent tile: a real elevated square swatch (Modifier.shadow
 * — a true drop shadow, not Card's tonal-elevation color blend, which would
 * otherwise wash out the exact color a swatch is supposed to preview),
 * a spring scale/elevation lift on selection, a genuine ripple on tap, and
 * an animated check badge. [content] draws the tile's fill — a flat color
 * for presets, an icon-on-surface treatment for Mono/Custom.
 */
@Composable
internal fun ColorTile(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    content: @Composable (Boolean) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else if (selected) 1.04f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "tileScale",
    )
    val elevation by animateDpAsState(
        targetValue = if (selected) 8.dp else 2.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "tileElevation",
    )
    val borderColor by androidx.compose.animation.animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "tileBorder",
    )
    val tileShape = RoundedCornerShape(20.dp)

    Column(
        modifier = modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                // Real shadow, not tonal elevation — keeps every tile's
                // color a true, undistorted preview of the accent it
                // represents (see GenerateScreen's ModeCard fix for why
                // Card's own elevation param is the wrong tool for this).
                .shadow(elevation = elevation, shape = tileShape, clip = false)
                .clip(tileShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = LocalIndication.current,
                    onClick = onClick,
                )
                .border(2.5.dp, borderColor, tileShape),
            contentAlignment = Alignment.Center,
        ) {
            content(selected)
            androidx.compose.animation.AnimatedVisibility(
                visible = selected,
                enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.scaleIn(),
                exit = androidx.compose.animation.fadeOut() + androidx.compose.animation.scaleOut(),
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
            ) {
                Box(
                    Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ColorWheelSheet(onDismiss: () -> Unit, onApply: (Color) -> Unit) {
    val sheetState = rememberModalBottomSheetState()
    var hue by remember { mutableStateOf(4f) }
    var saturation by remember { mutableStateOf(0.75f) }
    var lightness by remember { mutableStateOf(0.5f) }
    val previewColor = Color.hsl(hue, saturation, lightness)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .adaptiveContentWidth(maxWidth = 560.dp)
                .align(Alignment.CenterHorizontally)
                .padding(20.dp),
        ) {
            Text(stringResource(R.string.set_color_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(80.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(previewColor),
            )
            Spacer(Modifier.height(20.dp))
            Text(stringResource(R.string.set_hue), style = MaterialTheme.typography.labelLarge)
            Slider(value = hue, onValueChange = { hue = it }, valueRange = 0f..360f)
            Text(stringResource(R.string.set_sat), style = MaterialTheme.typography.labelLarge)
            Slider(value = saturation, onValueChange = { saturation = it }, valueRange = 0f..1f)
            Text(stringResource(R.string.set_light), style = MaterialTheme.typography.labelLarge)
            Slider(value = lightness, onValueChange = { lightness = it }, valueRange = 0.15f..0.85f)
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onDismiss, shape = ExpressivePillShape, modifier = Modifier.weight(1f).height(48.dp)) { Text(stringResource(R.string.common_cancel)) }
                Button(onClick = { onApply(previewColor) }, shape = ExpressivePillShape, modifier = Modifier.weight(1f).height(48.dp)) { Text(stringResource(R.string.common_apply)) }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

internal fun androidx.compose.foundation.lazy.LazyListScope.settingsAppearanceTabContent(
    viewModel: SettingsViewModel,
    theme: com.lastwave.app.data.repository.ThemeUiState?,
    misc: com.lastwave.app.data.local.MiscSettings,
    highlightedSettingId: String?,
    onOpenSeekbarStyleDialog: () -> Unit,
    onOpenLyricsSettingsSheet: () -> Unit,
    onOpenTranslationLanguageDialog: () -> Unit,
) {
                        item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionLabel(stringResource(R.string.settings_section_appearance))
                    SettingsGroup(rowCount = 17) { index, position ->
                        val notchCtx = LocalContext.current
                        when (index) {
                            0 -> ThemeModeSelectorCard(
                                currentThemeMode = theme?.themeMode ?: ThemeMode.SYSTEM,
                                onSelectThemeMode = viewModel::setThemeMode,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.theme_mode"),
                            )
                            1 -> AppIconSelectorCard(
                                currentIcon = theme?.appIcon ?: AppIcon.DEFAULT,
                                onSelectAppIcon = viewModel::setAppIcon,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.app_icon"),
                            )
                            2 -> SettingsToggleCard(
                                icon = Icons.Filled.AutoAwesome,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_nexora_theme),
                                subtitle = stringResource(R.string.settings_nexora_theme_sub),
                                checked = theme?.isNexoraTheme ?: false,
                                onCheckedChange = viewModel::setNexoraTheme,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.lastwave_theme"),
                            )
                            3 -> SettingsToggleCard(
                                icon = Icons.Filled.Contrast,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_amoled),
                                subtitle = stringResource(R.string.settings_amoled_sub),
                                checked = theme?.amoled ?: false,
                                enabled = theme?.themeMode != ThemeMode.LIGHT,
                                onCheckedChange = viewModel::setAmoled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.amoled"),
                            )
                            4 -> SettingsToggleCard(
                                icon = Icons.Filled.Palette,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_legacy_colors),
                                subtitle = stringResource(R.string.settings_legacy_colors_sub),
                                checked = theme?.useLegacyColors ?: false,
                                enabled = !(theme?.amoled ?: false),
                                onCheckedChange = viewModel::setLegacyColors,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.legacy_colors"),
                            )
                            5 -> SettingsToggleCard(
                                icon = Icons.Filled.Palette,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_dynamic_color),
                                subtitle = stringResource(R.string.settings_dynamic_color_sub),
                                checked = theme?.mode == AccentMode.DYNAMIC && !(theme?.isNexoraTheme ?: false),
                                onCheckedChange = { enabled ->
                                    if (enabled && (theme?.isNexoraTheme == true)) {
                                        viewModel.setNexoraTheme(false)
                                    }
                                    viewModel.setAccentMode(if (enabled) AccentMode.DYNAMIC else AccentMode.MANUAL)
                                },
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.dynamic_color"),
                            )
                            6 -> SettingsToggleCard(
                                icon = Icons.Filled.BubbleChart,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_liquid_glass),
                                subtitle = stringResource(R.string.settings_liquid_glass_sub),
                                checked = theme?.liquidGlass ?: true,
                                onCheckedChange = viewModel::setLiquidGlass,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.liquid_glass"),
                            )
                            15 -> {
                                SettingsToggleCard(
                                icon = Icons.Filled.BubbleChart,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = "Notch player",
                                subtitle = "Liquid glass pill under the camera cutout while music plays",
                                checked = com.lastwave.app.ui.overlay.NotchPlayerPrefs.enabled(notchCtx),
                                onCheckedChange = { notchOn ->
                                    com.lastwave.app.ui.overlay.NotchPlayerPrefs.setEnabled(notchCtx, notchOn)
                                    if (notchOn) {
                                        if (android.provider.Settings.canDrawOverlays(notchCtx)) {
                                            com.lastwave.app.ui.overlay.NotchPlayerService.maybeStart(notchCtx)
                                        } else {
                                            runCatching {
                                                notchCtx.startActivity(
                                                    android.content.Intent(
                                                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                        android.net.Uri.parse("package:" + notchCtx.packageName),
                                                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                                                )
                                            }
                                        }
                                    } else {
                                        com.lastwave.app.ui.overlay.NotchPlayerService.maybeStop(notchCtx)
                                    }
                                },
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.notch_player"),
                                )
                                if (com.lastwave.app.ui.overlay.NotchPlayerPrefs.enabled(notchCtx)) {
                                    NotchAnimControls(notchCtx)
                                    NotchLayoutControls(notchCtx)
                                }
                            }
                            7 -> SettingsToggleCard(
                                icon = Icons.Filled.Apps,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_md3_nav_bar),
                                subtitle = stringResource(R.string.settings_md3_nav_bar_sub),
                                checked = theme?.md3NavBar ?: false,
                                onCheckedChange = viewModel::setMd3NavBar,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.md3_nav_bar"),
                            )
                            8 -> SettingsToggleCard(
                                icon = Icons.Filled.VisibilityOff,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_hide_nav_tabs),
                                subtitle = stringResource(R.string.settings_hide_nav_tabs_sub),
                                checked = theme?.hideNavTabs ?: false,
                                onCheckedChange = viewModel::setHideNavTabs,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.hide_nav_tabs"),
                            )
                            6 -> SettingsToggleCard(
                                icon = Icons.Filled.ColorLens,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_dynamic_now_playing),
                                subtitle = stringResource(R.string.settings_dynamic_now_playing_sub),
                                checked = misc.dynamicNowPlayingEnabled,
                                onCheckedChange = viewModel::setDynamicNowPlaying,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.dynamic_now_playing"),
                            )
                            7 -> SettingsToggleCard(
                                icon = Icons.Filled.TextFields,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_app_font),
                                subtitle = stringResource(R.string.settings_app_font_sub),
                                checked = misc.useCustomFont,
                                onCheckedChange = viewModel::setUseCustomFont,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.app_font"),
                            )
                            8 -> SettingsToggleCard(
                                icon = Icons.Filled.FormatBold,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_bold_font),
                                subtitle = stringResource(R.string.settings_bold_font_sub),
                                checked = misc.useBoldFont,
                                onCheckedChange = viewModel::setUseBoldFont,
                                position = position,
                            )
                            9 -> SettingsToggleCard(
                                icon = Icons.Filled.Vibration,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_ui_haptics),
                                subtitle = stringResource(R.string.settings_ui_haptics_sub),
                                checked = theme?.uiHaptics ?: true,
                                onCheckedChange = viewModel::setUiHaptics,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.ui_haptics"),
                            )
                            13 -> SettingsToggleCard(
                                icon = Icons.Filled.VerticalAlignBottom,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_collapsing_nav_bar),
                                subtitle = stringResource(R.string.settings_collapsing_nav_bar_sub),
                                checked = misc.collapsingNavBar,
                                onCheckedChange = viewModel::setCollapsingNavBar,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.collapsing_nav_bar"),
                            )
                            14 -> SettingsToggleCard(
                                icon = Icons.Filled.MoreVert,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_legacy_track_menu),
                                subtitle = stringResource(R.string.settings_legacy_track_menu_sub),
                                checked = misc.useLegacyTrackMenu,
                                onCheckedChange = viewModel::setLegacyTrackMenu,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.legacy_track_menu"),
                            )
                            16 -> SettingsToggleCard(
                                icon = Icons.Filled.BubbleChart,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = "Support with ads",
                                subtitle = "Off by default. On: at most 3 short ads a day, then the whole day stays ad-free. Donations still help most.",
                                checked = com.lastwave.app.ui.ads.AdGate.enabled(notchCtx),
                                onCheckedChange = { adsOn ->
                                    com.lastwave.app.ui.ads.AdGate.setEnabled(notchCtx, adsOn)
                                },
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.support_ads"),
                            )
                        }
                    }
                }
            }

                        item {
                Column {
                    SectionLabel("Glass theme")
                    Spacer(Modifier.height(10.dp))
                    Card(
                        shape = CardOuterShape,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                "Liquid glass style",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(
                                    "classic" to "Classic",
                                    "bold" to "Bold",
                                    "chrome" to "Chrome",
                                ).forEach { (id, label) ->
                                    FilterChip(
                                        selected = (theme?.glassStyle ?: "classic") == id,
                                        onClick = { viewModel.setGlassTheme(id) },
                                        label = { Text(label) },
                                    )
                                }
                            }
                            Text(
                                "Bold: heavier frost. Chrome: stronger edge refraction with a shine.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

                        item {
                Column {
                    SectionLabel(stringResource(R.string.settings_section_accent))
                    Spacer(Modifier.height(10.dp))
                    Card(
                        shape = CardOuterShape,
                        colors = CardDefaults.cardColors(
                            containerColor = if (highlightedSettingId == "appearance.accent_preset") MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surfaceContainerHigh
                        ),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .settingHighlightGlow(
                                isHighlighted = (highlightedSettingId == "appearance.accent_preset"),
                                shape = CardOuterShape,
                            ),
                    ) {
                        Column(Modifier.padding(20.dp)) {
                            AccentPresetGrid(
                                currentMode = theme?.mode ?: AccentMode.MANUAL,
                                selectedHex = theme?.accentColorHex,
                                onPickPreset = { hex ->
                                    if (theme?.isNexoraTheme == true) {
                                        viewModel.setNexoraTheme(false)
                                    }
                                    viewModel.setManualAccent(Color(android.graphics.Color.parseColor(hex)))
                                },
                                onPickMono = {
                                    if (theme?.isNexoraTheme == true) {
                                        viewModel.setNexoraTheme(false)
                                    }
                                    viewModel.setAccentMode(AccentMode.MONOCHROME)
                                },
                                onPickCustom = viewModel::openColorWheel,
                            )
                        }
                    }
                }
            }

                        item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionLabel(stringResource(R.string.settings_section_experimental))
                    SettingsGroup(rowCount = 6) { index, position ->
                        when (index) {
                            0 -> SettingsToggleCard(
                                icon = Icons.Filled.Subtitles,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = "Word-by-word lyrics",
                                subtitle = if (misc.wordByWordLyrics) {
                                    "Real-time syllable sync & karaoke highlight"
                                } else {
                                    "Line-by-line synced lyrics"
                                },
                                checked = misc.wordByWordLyrics,
                                onCheckedChange = viewModel::setWordByWordLyrics,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.word_by_word_lyrics"),
                            )
                            1 -> SettingsActionCard(
                                icon = Icons.Filled.Waves,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_seekbar_style),
                                subtitle = when (misc.seekbarStyle) {
                                    SeekbarStyle.DEFAULT -> stringResource(R.string.settings_seekbar_style_default)
                                    SeekbarStyle.WAVY -> stringResource(R.string.settings_seekbar_style_wavy)
                                    SeekbarStyle.WAVEFORM -> stringResource(R.string.settings_seekbar_style_waveform)
                                },
                                onClick = { onOpenSeekbarStyleDialog() },
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.wavy_seekbar"),
                            )
                            2 -> SettingsToggleCard(
                                icon = Icons.Filled.RotateRight,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_rotating_background),
                                subtitle = if (misc.rotatingBackgroundEnabled) {
                                    stringResource(R.string.settings_rotating_background_on)
                                } else {
                                    stringResource(R.string.settings_rotating_background_off)
                                },
                                checked = misc.rotatingBackgroundEnabled,
                                onCheckedChange = viewModel::setRotatingBackgroundEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.rotating_background"),
                            )
                            3 -> SettingsToggleCard(
                                icon = Icons.Filled.Animation,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_lyrics_rotating_background),
                                subtitle = if (misc.lyricsRotatingBackgroundEnabled) {
                                    stringResource(R.string.settings_lyrics_rotating_background_on)
                                } else {
                                    stringResource(R.string.settings_lyrics_rotating_background_off)
                                },
                                checked = misc.lyricsRotatingBackgroundEnabled,
                                onCheckedChange = viewModel::setLyricsRotatingBackgroundEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.lyrics_rotating_background"),
                            )
                            4 -> SettingsToggleCard(
                                icon = Icons.Filled.Waves,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_fluid_beat_sync),
                                subtitle = if (misc.fluidBeatSyncEnabled) {
                                    stringResource(R.string.settings_fluid_beat_sync_on)
                                } else {
                                    stringResource(R.string.settings_fluid_beat_sync_off)
                                },
                                checked = misc.fluidBeatSyncEnabled,
                                onCheckedChange = viewModel::setFluidBeatSyncEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.fluid_beat_sync"),
                            )
                            5 -> SettingsActionCard(
                                icon = Icons.Filled.Lyrics,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_lyrics_settings),
                                subtitle = stringResource(R.string.settings_lyrics_settings_sub),
                                onClick = { onOpenLyricsSettingsSheet() },
                                position = position,
                                isHighlighted = false,
                            )
                        }
                    }
                    SettingsGroup(rowCount = 3) { index, position ->
                        when (index) {
                            0 -> SettingsActionCard(
                                icon = Icons.Filled.Translate,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.set_translation_language_title),
                                subtitle = if (misc.translationLanguage.isBlank()) {
                                    stringResource(R.string.set_translation_language_follows)
                                } else {
                                    translationLanguageName(misc.translationLanguage, Locale.getDefault())
                                },
                                onClick = { onOpenTranslationLanguageDialog() },
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.translation_language"),
                            )
                            1 -> SettingsToggleCard(
                                icon = Icons.Filled.SmartDisplay,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_music_video),
                                subtitle = if (misc.musicVideoEnabled) {
                                    stringResource(R.string.settings_music_video_on)
                                } else {
                                    stringResource(R.string.settings_music_video_off)
                                },
                                checked = misc.musicVideoEnabled,
                                onCheckedChange = viewModel::setMusicVideoEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.music_video"),
                            )
                            2 -> SettingsToggleCard(
                                icon = Icons.Filled.PlayCircle,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = "Button Now playing",
                                subtitle = if (misc.buttonNowPlayingEnabled) {
                                    "Floating button mode active • Card hidden"
                                } else {
                                    "Classic bottom now playing card"
                                },
                                checked = misc.buttonNowPlayingEnabled,
                                onCheckedChange = viewModel::setButtonNowPlayingEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.button_now_playing"),
                            )
                        }
                    }
                }
            }

                        item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionLabel(stringResource(R.string.settings_canvas_enabled))
                    val canvasRowCount = if (misc.canvasEnabled) 4 else 2
                    SettingsGroup(rowCount = canvasRowCount) { index, position ->
                        when (index) {
                            0 -> SettingsToggleCard(
                                icon = Icons.Filled.SmartDisplay,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_canvas_enabled),
                                subtitle = stringResource(R.string.settings_canvas_enabled_sub),
                                checked = misc.canvasEnabled,
                                onCheckedChange = viewModel::setCanvasEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.canvas_enabled"),
                            )
                            1 -> SettingsToggleCard(
                                icon = Icons.Filled.Visibility,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_canvas_full_bleed),
                                subtitle = stringResource(R.string.settings_canvas_full_bleed_sub),
                                checked = misc.canvasFullBleed,
                                onCheckedChange = viewModel::setCanvasFullBleed,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.canvas_full_bleed"),
                            )
                            2 -> SettingsToggleCard(
                                icon = Icons.Filled.AutoAwesome,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_canvas_gradient_blur),
                                subtitle = stringResource(R.string.settings_canvas_gradient_blur_sub),
                                checked = misc.canvasGradientBlurEnabled,
                                onCheckedChange = viewModel::setCanvasGradientBlurEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.canvas_gradient_blur"),
                            )
                            3 -> SettingsToggleCard(
                                icon = Icons.Filled.CloudDownload,
                                iconContainer = MaterialTheme.colorScheme.surfaceVariant,
                                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                                title = stringResource(R.string.settings_canvas_cellular),
                                subtitle = stringResource(R.string.settings_canvas_cellular_sub),
                                checked = misc.canvasOverCellular,
                                onCheckedChange = viewModel::setCanvasOverCellular,
                                position = position,
                                isHighlighted = (highlightedSettingId == "appearance.canvas_cellular"),
                            )
                        }
                    }
                }
            }

}

@Composable
internal fun NotchLayoutControls(ctx: android.content.Context) {
    val density = ctx.resources.displayMetrics.density
    val sizeState = remember {
        mutableStateOf(com.lastwave.app.ui.overlay.NotchPlayerPrefs.scalePct(ctx).toFloat())
    }
    val oxState = remember {
        mutableStateOf(com.lastwave.app.ui.overlay.NotchPlayerPrefs.offsetX(ctx) / density)
    }
    val oyState = remember {
        mutableStateOf(com.lastwave.app.ui.overlay.NotchPlayerPrefs.offsetY(ctx) / density)
    }
    fun push() {
        com.lastwave.app.ui.overlay.NotchPlayerPrefs.setLayout(
            ctx,
            (oxState.value * density).toInt(),
            (oyState.value * density).toInt(),
            sizeState.value.roundToInt(),
        )
        com.lastwave.app.ui.overlay.NotchPlayerService.applyLayout(ctx)
    }
    Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
        Text(
            "Size \u2022 ${sizeState.value.roundToInt()}%",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = sizeState.value,
            valueRange = 60f..160f,
            onValueChange = { sizeState.value = it },
            onValueChangeFinished = { push() },
        )
        Text(
            "Left / right \u2022 ${oxState.value.roundToInt()}dp",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = oxState.value,
            valueRange = -160f..160f,
            onValueChange = { oxState.value = it },
            onValueChangeFinished = { push() },
        )
        Text(
            "Up / down \u2022 ${oyState.value.roundToInt()}dp",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = oyState.value,
            valueRange = -20f..160f,
            onValueChange = { oyState.value = it },
            onValueChangeFinished = { push() },
        )
        TextButton(onClick = {
            sizeState.value = 100f
            oxState.value = 0f
            oyState.value = 0f
            push()
        }) { Text("Reset notch position") }
        Text(
            "Long-press the notch pill and drag it anywhere, too.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
internal fun NotchAnimControls(ctx: android.content.Context) {
    val styleState = remember {
        mutableStateOf(com.lastwave.app.ui.overlay.NotchPlayerPrefs.animStyle(ctx))
    }
    val names = listOf("Classic", "Beat bars", "Progress ring", "Liquid morph")
    val hints = listOf(
        "Five bars dance while music plays",
        "Bars pulse to the beat",
        "Progress wraps the camera",
        "Tap melts the card open",
    )
    Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
        Text("Pill animation", style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(6.dp))
        for (row in 0 until 2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (col in 0 until 2) {
                    val i = row * 2 + col
                    val selected = styleState.value == i
                    TextButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            styleState.value = i
                            com.lastwave.app.ui.overlay.NotchPlayerPrefs.setAnimStyle(ctx, i)
                            com.lastwave.app.ui.overlay.NotchPlayerService.applyLayout(ctx)
                        },
                        colors = ButtonDefaults.textButtonColors(
                            containerColor =
                                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                                else Color.Transparent,
                            contentColor =
                                if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                        ),
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                names[i],
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                fontSize = 12.sp,
                            )
                            Text(hints[i], fontSize = 9.sp, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}
