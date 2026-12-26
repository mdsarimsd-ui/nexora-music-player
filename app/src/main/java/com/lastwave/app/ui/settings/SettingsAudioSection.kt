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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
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




@Composable
internal fun CrossfadeDurationRow(
    seconds: Int,
    onSecondsChange: (Int) -> Unit,
    position: GroupPosition = GroupPosition.SINGLE,
    isHighlighted: Boolean = false,
) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    var sliderValue by remember { mutableStateOf(seconds.coerceIn(1, 12).toFloat()) }
    var isDragging by remember { mutableStateOf(false) }
    LaunchedEffect(seconds) {
        if (!isDragging) sliderValue = seconds.coerceIn(1, 12).toFloat()
    }
    val shape = groupShape(position)

    val blendStyle = when (sliderValue.roundToInt()) {
        in 1..2 -> "Quick DJ overlap"
        in 3..5 -> "Standard smooth blend"
        in 6..8 -> "Long musical transition"
        else -> "Extended cinematic crossfade"
    }

    Card(
        shape = shape,
        colors = CardDefaults.cardColors(
            containerColor = if (isHighlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier
            .fillMaxWidth()
            .settingHighlightGlow(isHighlighted = isHighlighted, shape = shape),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(
                    Icons.Filled.Tune,
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.set_xfade_dur), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    Text(
                        "${sliderValue.roundToInt()}s \u2022 $blendStyle",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        "${sliderValue.roundToInt()}s",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            Slider(
                value = sliderValue,
                onValueChange = { value ->
                    isDragging = true
                    val rounded = value.roundToInt().coerceIn(1, 12)
                    if (rounded.toFloat() != sliderValue) {
                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                        sliderValue = rounded.toFloat()
                        onSecondsChange(rounded)
                    }
                },
                onValueChangeFinished = {
                    isDragging = false
                },
                valueRange = 1f..12f,
                steps = 10,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(R.string.set_xfade_1), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                Text(stringResource(R.string.set_xfade_6), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                Text(stringResource(R.string.set_xfade_12), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
            }
        }
    }
}

@Composable
internal fun AutoMixControlsCard(
    settings: com.lastwave.app.playback.automix.api.AutoMixSettings,
    onDurationModeChange: (com.lastwave.app.playback.automix.api.TransitionDurationMode) -> Unit,
    onSecondsChange: (Int) -> Unit,
    onSpectralSweepsChange: (Boolean) -> Unit,
    position: GroupPosition = GroupPosition.SINGLE,
) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val shape = groupShape(position)

    val isInitialAuto = settings.durationMode == com.lastwave.app.playback.automix.api.TransitionDurationMode.AUTO
    var sliderValue by remember { mutableStateOf(if (isInitialAuto) 11f else settings.targetDurationSeconds.coerceIn(12, 30).toFloat()) }
    var isDragging by remember { mutableStateOf(false) }
    var isExpanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(settings.durationMode, settings.targetDurationSeconds) {
        if (!isDragging) {
            sliderValue = if (settings.durationMode == com.lastwave.app.playback.automix.api.TransitionDurationMode.AUTO) {
                11f
            } else {
                settings.targetDurationSeconds.coerceIn(12, 30).toFloat()
            }
        }
    }

    val isAuto = sliderValue.roundToInt() <= 11
    val displayValue = if (isAuto) "Auto" else "${sliderValue.roundToInt()}s"
    val durationDesc = if (isAuto) {
        "Auto \u2022 Phrase-matched transition"
    } else {
        "${sliderValue.roundToInt()}s \u2022 Custom DJ blend"
    }

    Card(
        shape = shape,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { isExpanded = !isExpanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Transition Duration",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        durationDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = displayValue,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                Spacer(Modifier.width(4.dp))
                IconButton(
                    onClick = { isExpanded = !isExpanded },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = if (isExpanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = if (isExpanded) "Collapse transition duration" else "Expand transition duration",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            AnimatedVisibility(visible = isExpanded) {
                Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                    Slider(
                        value = sliderValue,
                        onValueChange = { value ->
                            isDragging = true
                            val rounded = value.roundToInt()
                            if (rounded != sliderValue.roundToInt()) {
                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                            }
                            sliderValue = value

                            if (rounded <= 11) {
                                if (settings.durationMode != com.lastwave.app.playback.automix.api.TransitionDurationMode.AUTO) {
                                    onDurationModeChange(com.lastwave.app.playback.automix.api.TransitionDurationMode.AUTO)
                                }
                            } else {
                                if (settings.durationMode != com.lastwave.app.playback.automix.api.TransitionDurationMode.MANUAL) {
                                    onDurationModeChange(com.lastwave.app.playback.automix.api.TransitionDurationMode.MANUAL)
                                }
                                if (rounded != settings.targetDurationSeconds) {
                                    onSecondsChange(rounded)
                                }
                            }
                        },
                        onValueChangeFinished = {
                            isDragging = false
                            val rounded = sliderValue.roundToInt()
                            if (rounded <= 11) {
                                sliderValue = 11f
                                onDurationModeChange(com.lastwave.app.playback.automix.api.TransitionDurationMode.AUTO)
                            } else {
                                sliderValue = rounded.toFloat()
                                onDurationModeChange(com.lastwave.app.playback.automix.api.TransitionDurationMode.MANUAL)
                                onSecondsChange(rounded)
                            }
                        },
                        valueRange = 11f..30f,
                        steps = 18,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Auto", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                        Text("20s", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                        Text("30s", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onSpectralSweepsChange(!settings.spectralFilterSweepsEnabled) }
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconBadge(
                    icon = Icons.Filled.FilterTiltShift,
                    container = MaterialTheme.colorScheme.tertiaryContainer,
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "Bass swap",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Hands the low end over on the beat so basslines never stack",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = settings.spectralFilterSweepsEnabled,
                    onCheckedChange = onSpectralSweepsChange,
                    thumbContent = if (settings.spectralFilterSweepsEnabled) {
                        {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = null,
                                modifier = Modifier.size(androidx.compose.material3.SwitchDefaults.IconSize),
                            )
                        }
                    } else null,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MusicHapticsControlsCard(
    config: MusicHapticsConfig,
    isHardwareAvailable: Boolean,
    isUsbExclusiveActive: Boolean,
    onModeChange: (MusicHapticsMode) -> Unit,
    onIntensityChange: (MusicHapticsIntensity) -> Unit,
    onEngineModeChange: (MusicHapticsEngineMode) -> Unit,
    onBatterySaverChange: (Boolean) -> Unit,
    position: GroupPosition = GroupPosition.SINGLE,
) {
    val shape = groupShape(position)

    Card(
        shape = shape,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            if (isUsbExclusiveActive) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f),
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            text = "Paused while Bit-Perfect USB DAC bypass is active",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            // 1. Mode Selector Chips
            Text(
                text = "Haptic Mode",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MusicHapticsMode.entries.forEach { mode ->
                    val isSelected = config.mode == mode
                    FilterChip(
                        selected = isSelected,
                        onClick = { onModeChange(mode) },
                        label = {
                            Text(
                                mode.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Text(
                text = config.mode.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, bottom = 12.dp),
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Spacer(Modifier.height(12.dp))

            // 2. Intensity Segmented Button Chips
            Text(
                text = "Vibration Intensity",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MusicHapticsIntensity.entries.forEach { intensity ->
                    val isSelected = config.intensity == intensity
                    FilterChip(
                        selected = isSelected,
                        onClick = { onIntensityChange(intensity) },
                        label = {
                            Text(
                                intensity.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Text(
                text = when (config.intensity) {
                    MusicHapticsIntensity.LIGHT -> "Subtle 35% pulse for relaxed listening"
                    MusicHapticsIntensity.MEDIUM -> "Balanced 65% pulse tuned for standard rhythm"
                    MusicHapticsIntensity.STRONG -> "Full 100% kick for heavy bass drops & transients"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, bottom = 12.dp),
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Spacer(Modifier.height(12.dp))

            // 3. Engine Routing Selector
            Text(
                text = "Engine Routing",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MusicHapticsEngineMode.entries.forEach { engine ->
                    val isSelected = config.engineMode == engine
                    val isEnabled = engine != MusicHapticsEngineMode.HARDWARE_NATIVE || isHardwareAvailable
                    FilterChip(
                        selected = isSelected,
                        enabled = isEnabled,
                        onClick = { onEngineModeChange(engine) },
                        label = {
                            Text(
                                when (engine) {
                                    MusicHapticsEngineMode.AUTO -> "Auto"
                                    MusicHapticsEngineMode.DSP_PRECISION -> "DSP"
                                    MusicHapticsEngineMode.HARDWARE_NATIVE -> "Hardware"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            val engineDesc = when (config.engineMode) {
                MusicHapticsEngineMode.AUTO -> if (isHardwareAvailable) "Hardware HapticGenerator for Whole Song; DSP for filtered modes" else "Precision Media3 DSP engine active"
                MusicHapticsEngineMode.DSP_PRECISION -> "Precision Media3 transient analyzer (consistent across all devices)"
                MusicHapticsEngineMode.HARDWARE_NATIVE -> if (isHardwareAvailable) "Android 12+ hardware HapticGenerator coupled to audio HAL" else "Unavailable on this hardware (falling back to DSP)"
            }
            Text(
                text = engineDesc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, bottom = 12.dp),
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Spacer(Modifier.height(12.dp))

            // 4. Battery Saver Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Pause on Battery Saver",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "Preserves battery when Android Power Saver is active",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = config.pauseOnBatterySaver,
                    onCheckedChange = onBatterySaverChange,
                )
            }
        }
    }
}



internal fun loudnessModeTitle(context: android.content.Context, mode: LoudnessMode): String = when (mode) {
    LoudnessMode.TRACK -> context.getString(R.string.set_loud_track)
    LoudnessMode.ALBUM -> context.getString(R.string.set_loud_album)
    else -> context.getString(R.string.set_loud_off)
}

internal fun loudnessModeSubtitle(context: android.content.Context, mode: LoudnessMode): String = when (mode) {
    LoudnessMode.TRACK -> context.getString(R.string.set_loud_track_sub)
    LoudnessMode.ALBUM -> context.getString(R.string.set_loud_album_sub)
    else -> context.getString(R.string.set_loud_off_sub)
}

@Composable
internal fun clarityPresetName(preset: com.lastwave.app.playback.ClarityPreset): String = stringResource(
    when (preset.key) {
        "speaker" -> R.string.set_preset_speaker
        "headphone" -> R.string.set_preset_headphone
        "dac" -> R.string.set_preset_dac
        else -> R.string.set_preset_reference
    },
)

@Composable
internal fun clarityPresetDescription(preset: com.lastwave.app.playback.ClarityPreset): String = stringResource(
    when (preset.key) {
        "speaker" -> R.string.set_preset_speaker_desc
        "headphone" -> R.string.set_preset_headphone_desc
        "dac" -> R.string.set_preset_dac_desc
        else -> R.string.set_preset_reference_desc
    },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LoudnessModeDialog(
    current: LoudnessMode,
    onSelect: (LoudnessMode) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.set_loud_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    stringResource(R.string.set_loud_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                LoudnessMode.entries.forEach { mode ->
                    val selected = mode == current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(mode) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected, onClick = { onSelect(mode) })
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                loudnessModeTitle(LocalContext.current, mode),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                            )
                            Text(
                                loudnessModeSubtitle(LocalContext.current, mode),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_done)) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClarityPresetDialog(
    currentIndex: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.set_clarity_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    "Tunes the Studio Master Clarity chain to the output. Reference is the unmodified shipping curve.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                ClarityPresets.ALL.forEach { preset ->
                    val selected = preset.index == currentIndex
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(preset.index) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected, onClick = { onSelect(preset.index) })
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                clarityPresetName(preset),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                            )
                            Text(
                                clarityPresetDescription(preset),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_done)) }
        },
    )
}

internal fun androidx.compose.foundation.lazy.LazyListScope.settingsAudioTabContent(
    viewModel: SettingsViewModel,
    context: android.content.Context,
    misc: com.lastwave.app.data.local.MiscSettings,
    eq: EqualizerSettings,
    loudness: com.lastwave.app.playback.LoudnessSettings,
    usbExclusiveEnabled: Boolean,
    internalDirectEnabled: Boolean,
    internalDirectAvailability: com.lastwave.app.playback.InternalDirectAvailability,
    forceSoftwareVolume: Boolean,
    highlightedSettingId: String?,
    onOpenQualityDialog: (editingCellular: Boolean) -> Unit,
    onOpenDownloadQualityDialog: () -> Unit,
    onOpenLoudnessDialog: () -> Unit,
    onOpenEqSheet: () -> Unit,
    onOpenAutoEq: () -> Unit,
    onOpenHiResStartDialog: () -> Unit,
    onOpenClarityPresetDialog: () -> Unit,
) {
                        item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionLabel(stringResource(R.string.settings_section_audio))
                    val wifiQualitySubtitle = streamingQualityLabel(misc.wifiStreamingQuality)
                    val cellularQualitySubtitle = streamingQualityLabel(misc.cellularStreamingQuality)
                    val downloadQualitySubtitle = when (misc.downloadQuality) {
                        28 -> "Dolby Atmos (Spatial Immersive Audio)"
                        27 -> "Hi-Res (24-bit / 192 kHz FLAC)"
                        7 -> "Hi-Res (24-bit / 96 kHz FLAC)"
                        6 -> "CD Lossless (16-bit / 44.1 kHz FLAC)"
                        5 -> "Standard (320 kbps MP3)"
                        4 -> "Data Saver (96 kbps HE-AAC)"
                        -1 -> "YouTube Music (AAC / Opus)"
                        else -> "Hi-Res (24-bit / 192 kHz FLAC)"
                    }

                    val isIgnored = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)
                    val audioRows = buildList<@Composable (GroupPosition) -> Unit> {
                        add { position ->
                            SettingsActionCard(
                                icon = Icons.Filled.Wifi,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = "Wi-Fi streaming quality",
                                subtitle = wifiQualitySubtitle,
                                onClick = {
                                    onOpenQualityDialog(false)
                                },
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.streaming_quality" || highlightedSettingId == "audio.wifi_streaming_quality"),
                            )
                        }
                        add { position ->
                            SettingsActionCard(
                                icon = Icons.Filled.SignalCellularAlt,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = "Cellular streaming quality",
                                subtitle = cellularQualitySubtitle,
                                onClick = {
                                    onOpenQualityDialog(true)
                                },
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.cellular_streaming_quality"),
                            )
                        }
                        add { position ->
                            SettingsActionCard(
                                icon = Icons.Filled.CloudDownload,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_download_quality),
                                subtitle = "$downloadQualitySubtitle \u2022 Lossless & YouTube",
                                onClick = { onOpenDownloadQualityDialog() },
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.download_quality"),
                            )
                        }
                        add { position ->
                            SettingsActionCard(
                                icon = Icons.Filled.HighQuality,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = "Playback start",
                                subtitle = misc.hiResStart.title,
                                onClick = { onOpenHiResStartDialog() },
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.auto_upgrade_hi_res"),
                            )
                        }
                        add { position ->
                            SettingsToggleCard(
                                icon = Icons.Filled.Tune,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_bit_perfect),
                                subtitle = if (misc.isBitPerfectEnabled) {
                                    stringResource(R.string.settings_bit_perfect_on_detail)
                                } else {
                                    stringResource(R.string.settings_bit_perfect_off_detail)
                                },
                                checked = misc.isBitPerfectEnabled,
                                onCheckedChange = viewModel::setBitPerfectEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.bit_perfect"),
                            )
                        }
                        val hfSettings by viewModel.autoMixSettings.collectAsStateWithLifecycle()
                        add { position ->
                            SettingsToggleCard(
                                icon = QualityGlyphs.AutoMix,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = "AutoMix",
                                subtitle = if (hfSettings.autoMixEnabled) {
                                    if (hfSettings.durationMode == com.lastwave.app.playback.automix.api.TransitionDurationMode.AUTO) {
                                        "Active \u2022 Phrase-matched transition (Auto)"
                                    } else {
                                        "Active \u2022 Custom DJ blend (${hfSettings.targetDurationSeconds}s)"
                                    }
                                } else {
                                    "Beat-matched mixes when the songs allow, clean fades when not"
                                },
                                checked = hfSettings.autoMixEnabled,
                                onCheckedChange = viewModel::setAutoMixEnabled,
                                position = position,
                            )
                        }
                        if (hfSettings.autoMixEnabled) {
                            add { position ->
                                AutoMixControlsCard(
                                    settings = hfSettings,
                                    onDurationModeChange = viewModel::setAutoMixDurationMode,
                                    onSecondsChange = viewModel::setAutoMixTargetSeconds,
                                    onSpectralSweepsChange = viewModel::setAutoMixSpectralSweeps,
                                    position = position,
                                )
                            }
                        }
                        add { position ->
                            SettingsToggleCard(
                                icon = QualityGlyphs.MusicHaptics,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = "Music Haptics",
                                subtitle = if (misc.musicHapticsEnabled) {
                                    "Physical rhythm synchronization via phone's haptic motor (Active)"
                                } else {
                                    "Physical rhythm synchronization via phone's haptic motor"
                                },
                                checked = misc.musicHapticsEnabled,
                                onCheckedChange = viewModel::setMusicHapticsEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.music_haptics"),
                            )
                        }
                        add { position ->
                            SettingsToggleCard(
                                icon = Icons.Filled.QueuePlayNext,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = "Autoplay similar songs",
                                subtitle = if (misc.autoplaySimilarEnabled) {
                                    "When the queue ends, keep playing similar songs"
                                } else {
                                    "Stop when the queue ends; nothing is added automatically"
                                } ,
                                checked = misc.autoplaySimilarEnabled,
                                onCheckedChange = viewModel::setAutoplaySimilarEnabled,
                                position = position,
                            )
                        }
                        add { position ->
                            SettingsToggleCard(
                                icon = QualityGlyphs.Crossfade,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_crossfade),
                                subtitle = if (misc.crossfadeEnabled && misc.isBitPerfectEnabled) {
                                    "Paused while Bit-Perfect is enabled"
                                } else if (misc.crossfadeEnabled) {
                                    "Smooth transition between tracks \u2022 ${misc.crossfadeSeconds} sec"
                                } else {
                                    "Blend the end of a track into the next one"
                                },
                                checked = misc.crossfadeEnabled,
                                onCheckedChange = viewModel::setCrossfadeEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.crossfade"),
                            )
                        }
                        if (misc.crossfadeEnabled) {
                            add { position ->
                                CrossfadeDurationRow(
                                    seconds = misc.crossfadeSeconds,
                                    onSecondsChange = viewModel::setCrossfadeSeconds,
                                    position = position,
                                    isHighlighted = (highlightedSettingId == "audio.crossfade_duration"),
                                )
                            }
                        }
                        add { position ->
                            SettingsToggleCard(
                                icon = Icons.Filled.StayCurrentPortrait,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_keep_lyrics_screen_awake),
                                subtitle = stringResource(R.string.settings_keep_lyrics_screen_awake_desc),
                                checked = misc.keepLyricsScreenAwake,
                                onCheckedChange = viewModel::setKeepLyricsScreenAwake,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.keep_lyrics_screen_awake"),
                            )
                        }
                        add { position ->
                            SettingsToggleCard(
                                icon = Icons.Filled.StopCircle,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_stop_on_recents),
                                subtitle = if (misc.stopPlaybackOnTaskRemoved) {
                                    stringResource(R.string.settings_stop_on_recents_on)
                                } else {
                                    stringResource(R.string.settings_stop_on_recents_off)
                                },
                                checked = misc.stopPlaybackOnTaskRemoved,
                                onCheckedChange = viewModel::setStopPlaybackOnTaskRemoved,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.stop_on_recents"),
                            )
                        }
                        add { position ->
                            SettingsToggleCard(
                                icon = Icons.AutoMirrored.Rounded.VolumeOff,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_pause_on_zero_volume),
                                subtitle = stringResource(R.string.settings_pause_on_zero_volume_desc),
                                checked = misc.pauseOnZeroVolume,
                                onCheckedChange = viewModel::setPauseOnZeroVolume,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.pause_on_zero_volume"),
                            )
                        }
                        add { position ->
                            SettingsToggleCard(
                                icon = Icons.Filled.Downloading,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_download_lyrics),
                                subtitle = if (misc.downloadLyrics) {
                                    "Save .lrc companion files & embed lyrics in downloads"
                                } else {
                                    "Do not fetch or save lyrics when downloading"
                                },
                                checked = misc.downloadLyrics,
                                onCheckedChange = viewModel::setDownloadLyrics,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.download_lyrics"),
                            )
                        }
                        if (!isIgnored) {
                            add { position ->
                                SettingsActionCard(
                                    icon = Icons.Filled.Bolt,
                                    iconContainer = MaterialTheme.colorScheme.errorContainer,
                                    iconTint = MaterialTheme.colorScheme.onErrorContainer,
                                    title = stringResource(R.string.settings_battery_title),
                                    subtitle = stringResource(R.string.set_battery_restricted),
                                    onClick = { BatteryOptimizationHelper.requestIgnoreBatteryOptimizations(context) },
                                    position = position,
                                    isHighlighted = (highlightedSettingId == "audio.battery_optimization"),
                                )
                            }
                        }
                    }
                    SettingsGroup(rowCount = audioRows.size) { index, position ->
                        audioRows[index](position)
                    }
                }
            }

                        item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionLabel("Output & Loudness")
                    val loudnessSubtitle = when (loudness.mode) {
                        LoudnessMode.TRACK -> "Track \u2022 Match every track to -14 LUFS"
                        LoudnessMode.ALBUM -> "Album \u2022 Keep intentional album dynamics"
                        else -> "Off \u2022 Play tagged tracks at original level"
                    }
                    SettingsGroup(rowCount = 12) { index, position ->
                        when (index) {
                            0 -> SettingsToggleCard(
                                icon = Icons.Filled.Usb,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.set_usb_title),
                                subtitle = if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
                                    stringResource(R.string.set_usb_old)
                                } else if (usbExclusiveEnabled || misc.isBitPerfectEnabled) {
                                    stringResource(R.string.set_usb_on)
                                } else {
                                    stringResource(R.string.set_usb_off)
                                },
                                checked = usbExclusiveEnabled,
                                onCheckedChange = viewModel::setUsbExclusiveEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.usb_exclusive"),
                            )
                            1 -> {
                                // Probe what this output accepts only once the row is on screen.
                                LaunchedEffect(Unit) { viewModel.refreshInternalDirectAvailability() }
                                SettingsToggleCard(
                                icon = Icons.Filled.SpeakerPhone,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_internal_direct),
                                subtitle = when {
                                    !internalDirectEnabled -> stringResource(R.string.settings_internal_direct_off)
                                    internalDirectAvailability.available ->
                                        stringResource(R.string.settings_internal_direct_on)
                                    else -> stringResource(
                                        R.string.settings_internal_direct_inactive,
                                        stringResource(com.lastwave.app.playback.internalFailureDetail(internalDirectAvailability.reason)),
                                    )
                                },
                                checked = internalDirectEnabled,
                                // Greyed out only when this device can never bypass the mixer.
                                // A route- or format-specific refusal must not lock the toggle:
                                // turning it off used to grey it out until the app restarted.
                                enabled = internalDirectEnabled || internalDirectAvailability.canEnable,
                                onCheckedChange = viewModel::setInternalDirectEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.internal_direct"),
                            )
                            }
                            2 -> SettingsToggleCard(
                                icon = Icons.Filled.VolumeDown,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_force_sw_volume),
                                subtitle = if (forceSoftwareVolume) {
                                    stringResource(R.string.settings_force_sw_volume_on)
                                } else {
                                    stringResource(R.string.settings_force_sw_volume_off)
                                },
                                checked = forceSoftwareVolume,
                                onCheckedChange = viewModel::setForceSoftwareVolume,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.force_software_volume"),
                            )
                            3 -> SettingsActionCard(
                                icon = Icons.Filled.VolumeUp,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.set_loud_title),
                                subtitle = loudnessSubtitle,
                                onClick = { onOpenLoudnessDialog() },
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.loudness_normalization"),
                            )
                            4 -> SettingsActionCard(
                                icon = Icons.Filled.GraphicEq,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.settings_equalizer),
                                subtitle = if (misc.isBitPerfectEnabled && eq.enabled) {
                                    stringResource(R.string.set_eq_on_preset, eq.presetName)
                                } else if (eq.enabled) {
                                    stringResource(R.string.set_eq_on_band, eq.presetName)
                                } else {
                                    "Shape your sound across 15 frequencies"
                                },
                                onClick = { onOpenEqSheet() },
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.equalizer"),
                            )
                            5 -> SettingsToggleCard(
                                icon = Icons.Filled.SurroundSound,
                                iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                title = stringResource(R.string.set_sys_fx_title),
                                subtitle = if (misc.systemEffectsMode) {
                                    stringResource(R.string.set_sys_fx_on)
                                } else {
                                    stringResource(R.string.set_sys_fx_off)
                                },
                                checked = misc.systemEffectsMode,
                                onCheckedChange = viewModel::setSystemEffectsMode,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.system_audio_effects"),
                            )
                            6 -> SettingsToggleCard(
                                icon = Icons.Filled.Waves,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_studio_clarity),
                                subtitle = if (misc.isStudioMasterClarityEnabled) {
                                    stringResource(R.string.settings_studio_clarity_on)
                                } else {
                                    stringResource(R.string.settings_studio_clarity_off)
                                },
                                checked = misc.isStudioMasterClarityEnabled,
                                onCheckedChange = viewModel::setStudioMasterClarity,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.studio_clarity"),
                            )
                            7 -> SettingsActionCard(
                                icon = Icons.Filled.Tune,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.settings_clarity_preset),
                                subtitle = if (misc.isStudioMasterClarityEnabled && !misc.isBitPerfectEnabled) {
                                    val activePreset = ClarityPresets.fromIndex(misc.clarityPreset)
                                    "${clarityPresetName(activePreset)} \u2022 ${clarityPresetDescription(activePreset)}"
                                } else {
                                    stringResource(R.string.settings_studio_clarity_off)
                                },
                                onClick = { onOpenClarityPresetDialog() },
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.clarity_preset"),
                            )
                            8 -> SettingsToggleCard(
                                icon = Icons.Filled.SurroundSound,
                                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                title = stringResource(R.string.set_clarity_bypass),
                                subtitle = stringResource(R.string.settings_clarity_bypass_sub),
                                checked = misc.clarityAtmosBypass,
                                onCheckedChange = viewModel::setClarityAtmosBypass,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.clarity_atmos_bypass"),
                            )
                            9 -> SettingsToggleCard(
                                icon = Icons.Filled.Headphones,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.settings_headphone_crossfeed),
                                subtitle = when {
                                    misc.isBitPerfectEnabled -> stringResource(R.string.settings_headphone_crossfeed_bypassed)
                                    misc.isHeadphoneCrossfeedEnabled -> stringResource(R.string.settings_headphone_crossfeed_on)
                                    else -> stringResource(R.string.settings_headphone_crossfeed_off)
                                },
                                checked = misc.isHeadphoneCrossfeedEnabled,
                                onCheckedChange = viewModel::setHeadphoneCrossfeedEnabled,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.headphone_crossfeed"),
                            )
                            10 -> SettingsActionCard(
                                icon = Icons.Filled.Headphones,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = stringResource(R.string.autoeq_title),
                                subtitle = com.lastwave.app.ui.settings.autoeq.autoEqSummary(),
                                onClick = { onOpenAutoEq() },
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.autoeq"),
                            )
                            11 -> SettingsToggleCard(
                                icon = Icons.Filled.LinearScale,
                                iconContainer = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                title = "Show Auto EQ in volume panel",
                                subtitle = "Show AutoEQ and Parametric EQ shortcut in Now Playing audio controls sheet",
                                checked = misc.showAutoEqInVolumePanel,
                                onCheckedChange = viewModel::setShowAutoEqInVolumePanel,
                                position = position,
                                isHighlighted = (highlightedSettingId == "audio.show_autoeq_in_volume_panel"),
                            )
                        }
                    }
                }
            }
}

internal fun streamingQualityLabel(quality: Int): String = when (quality) {
    CELLULAR_QUALITY_AUTO -> "Auto"
    28 -> "Dolby Atmos"
    27, 7 -> "Hi-Res Lossless"
    6 -> "CD Lossless"
    5 -> "Standard (320 kbps)"
    4 -> "Data Saver"
    -1 -> "YouTube Music"
    else -> "Hi-Res Lossless"
}
