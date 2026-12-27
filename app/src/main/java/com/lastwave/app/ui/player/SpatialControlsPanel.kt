package com.lastwave.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lastwave.app.playback.SpatialPath
import com.lastwave.app.playback.SpatializationMode
import com.lastwave.app.ui.theme.LiquidGlassPreset
import com.lastwave.app.ui.theme.LiquidGlassSurface
import com.lastwave.app.ui.theme.LocalLiquidGlass
import com.lastwave.app.ui.theme.liquidGlassChrome
import com.lastwave.app.ui.theme.liquidGlassContainerColor

@Composable
internal fun SpatialHeaderPill(
    mode: SpatializationMode,
    panelOpen: Boolean,
    isThemeLight: Boolean,
    onSelectMode: (SpatializationMode) -> Unit,
    onOpenPanel: () -> Unit,
    onTogglePanel: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
) {
    val haptic = LocalHapticFeedback.current
    val active = mode != SpatializationMode.OFF
    LiquidGlassSurface(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
            when {
                mode == SpatializationMode.OFF -> {
                    onSelectMode(SpatializationMode.D8)
                    onOpenPanel()
                }
                !panelOpen -> onOpenPanel()
                mode == SpatializationMode.D8 -> {
                    onSelectMode(SpatializationMode.D16)
                    onOpenPanel()
                }
                else -> onSelectMode(SpatializationMode.OFF)
            }
        },
        onLongClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onTogglePanel()
        },
        shape = CircleShape,
        color = if (active) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
        } else {
            liquidGlassContainerColor(
                if (isThemeLight) Color.Black.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.14f),
            )
        },
        contentColor = if (active) {
            MaterialTheme.colorScheme.primary
        } else if (isThemeLight) {
            Color(0xFF222226)
        } else {
            Color.White.copy(alpha = 0.94f)
        },
        glassModifier = Modifier.liquidGlassChrome(
            CircleShape,
            LocalLiquidGlass.current,
            LiquidGlassPreset.FloatingControls,
        ),
        modifier = modifier.size(size),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = if (active) mode.label else "8D",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
internal fun SpatialControlPanel(
    mode: SpatializationMode,
    path: SpatialPath,
    speed: Float,
    intensity: Float,
    roomSpace: Float,
    vocalFocus: Float = 0.65f,
    beatSync: Boolean = false,
    isThemeLight: Boolean,
    bitPerfectBypassActive: Boolean = false,
    onInteraction: () -> Unit,
    onSelectMode: (SpatializationMode) -> Unit,
    onSelectPath: (SpatialPath) -> Unit,
    onSpeedChange: (Float, Boolean) -> Unit,
    onIntensityChange: (Float, Boolean) -> Unit,
    onRoomSpaceChange: (Float, Boolean) -> Unit,
    onVocalFocusChange: (Float, Boolean) -> Unit = { _, _ -> },
    onBeatSyncToggle: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    var speedDrag by remember { mutableStateOf<Float?>(null) }
    var intensityDrag by remember { mutableStateOf<Float?>(null) }
    var spaceDrag by remember { mutableStateOf<Float?>(null) }
    var vocalDrag by remember { mutableStateOf<Float?>(null) }

    val baseContentColor = if (isThemeLight) Color(0xFF222226) else Color.White.copy(alpha = 0.94f)
    val chipNeutralBg = liquidGlassContainerColor(
        if (isThemeLight) Color.Black.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.10f),
    )
    val chipActiveBg = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)

    LiquidGlassSurface(
        onClick = { onInteraction() },
        shape = RoundedCornerShape(24.dp),
        color = liquidGlassContainerColor(
            if (isThemeLight) Color.Black.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.14f),
        ),
        contentColor = baseContentColor,
        glassModifier = Modifier.liquidGlassChrome(
            RoundedCornerShape(24.dp),
            LocalLiquidGlass.current,
            LiquidGlassPreset.FloatingControls,
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Direct Off / 8D / 16D selector row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SpatializationMode.entries.forEach { option ->
                    val selected = mode == option
                    SpatialChip(
                        label = option.label,
                        selected = selected,
                        activeBg = chipActiveBg,
                        neutralBg = chipNeutralBg,
                        baseContentColor = baseContentColor,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                            onInteraction()
                            onSelectMode(option)
                        },
                    )
                }
            }

            // Trajectory path chips (Classic / Orbit / Figure 8)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SpatialPath.entries.forEach { pathOption ->
                    val selected = path == pathOption
                    SpatialChip(
                        label = pathOption.label,
                        selected = selected,
                        activeBg = chipActiveBg,
                        neutralBg = chipNeutralBg,
                        baseContentColor = baseContentColor,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                            onInteraction()
                            onSelectPath(pathOption)
                        },
                    )
                }
            }

            SpatialSliderRow(
                leftLabel = "Slow",
                rightLabel = "Fast",
                value = speedDrag ?: speed,
                valueRange = 0.4f..2.2f,
                onValueChange = {
                    speedDrag = it
                    onInteraction()
                    onSpeedChange(it, false)
                },
                onValueChangeFinished = {
                    speedDrag?.let { onSpeedChange(it, true) }
                    speedDrag = null
                },
            )

            SpatialSliderRow(
                leftLabel = "Subtle",
                rightLabel = "Full",
                value = intensityDrag ?: intensity,
                valueRange = 0f..1f,
                onValueChange = {
                    intensityDrag = it
                    onInteraction()
                    onIntensityChange(it, false)
                },
                onValueChangeFinished = {
                    intensityDrag?.let { onIntensityChange(it, true) }
                    intensityDrag = null
                },
            )

            SpatialSliderRow(
                leftLabel = "Dry",
                rightLabel = "Hall",
                value = spaceDrag ?: roomSpace,
                valueRange = 0f..1f,
                onValueChange = {
                    spaceDrag = it
                    onInteraction()
                    onRoomSpaceChange(it, false)
                },
                onValueChangeFinished = {
                    spaceDrag?.let { onRoomSpaceChange(it, true) }
                    spaceDrag = null
                },
            )

            SpatialSliderRow(
                leftLabel = "Natural",
                rightLabel = "Vocals",
                value = vocalDrag ?: vocalFocus,
                valueRange = 0f..1f,
                onValueChange = {
                    vocalDrag = it
                    onInteraction()
                    onVocalFocusChange(it, false)
                },
                onValueChangeFinished = {
                    vocalDrag?.let { onVocalFocusChange(it, true) }
                    vocalDrag = null
                },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SpatialChip(
                    label = if (beatSync) "Beat Sync · On" else "Beat Sync · Off",
                    selected = beatSync,
                    activeBg = chipActiveBg,
                    neutralBg = chipNeutralBg,
                    baseContentColor = baseContentColor,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onInteraction()
                        onBeatSyncToggle(!beatSync)
                    },
                )
            }

            if (bitPerfectBypassActive && mode != SpatializationMode.OFF) {
                Text(
                    text = "Paused while Bit-Perfect / Direct bypass is active",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun SpatialChip(
    label: String,
    selected: Boolean,
    activeBg: Color,
    neutralBg: Color,
    baseContentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LiquidGlassSurface(
        onClick = onClick,
        shape = CircleShape,
        color = if (selected) activeBg else neutralBg,
        contentColor = if (selected) MaterialTheme.colorScheme.primary else baseContentColor,
        glassModifier = Modifier.liquidGlassChrome(
            CircleShape,
            LocalLiquidGlass.current,
            LiquidGlassPreset.FloatingControls,
        ),
        modifier = modifier.height(36.dp),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun SpatialSliderRow(
    leftLabel: String,
    rightLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = leftLabel,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            modifier = Modifier.width(48.dp),
        )
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 6.dp),
        )
        Text(
            text = rightLabel,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            modifier = Modifier.width(42.dp),
        )
    }
}
