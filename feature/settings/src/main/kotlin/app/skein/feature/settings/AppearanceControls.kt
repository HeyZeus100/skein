package app.skein.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinFilterChip
import app.skein.core.designsystem.components.SkeinSegmentedControl
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.ChatActivityDisplayMode
import app.skein.core.designsystem.theme.SkeinColorPreset
import app.skein.core.designsystem.theme.SkeinColors
import app.skein.core.designsystem.theme.SkeinDensityMode
import app.skein.core.designsystem.theme.SkeinRadius
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.designsystem.theme.SkeinThemeMode

/**
 * Three-way System / Light / Dark control (bd `skein-l9oi`, spec §8.1:
 * "follows system, override in Settings").
 */
@Composable
fun ThemeModeRow(
    mode: SkeinThemeMode,
    onModeChange: (SkeinThemeMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = SkeinSpacing.space16, vertical = SkeinSpacing.space12),
    ) {
        Text(text = "Theme", style = MaterialTheme.typography.bodyLarge)
        SkeinSegmentedControl(
            options = OPTIONS,
            selected = mode,
            onSelect = onModeChange,
            label = ::labelOf,
            modifier = Modifier.padding(top = SkeinSpacing.space8),
        )
    }
}

/** T3 Code-inspired built-in palette preset picker (offline, WCAG AA). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColorPresetRow(
    preset: SkeinColorPreset,
    onPresetChange: (SkeinColorPreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val colors = MaterialTheme.colorScheme
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = SkeinSpacing.space16, vertical = SkeinSpacing.space12),
    ) {
        Text(text = "Colour palette", style = MaterialTheme.typography.bodyLarge)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
            verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
            modifier = Modifier.padding(top = SkeinSpacing.space8),
        ) {
            SkeinColorPreset.entries.forEach { entry ->
                val isSelected = entry == preset
                val shape = RoundedCornerShape(SkeinRadius.radiusSm)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                    modifier =
                        Modifier
                            .heightIn(min = SkeinSize.touchTarget)
                            .clip(shape)
                            .background(if (isSelected) colors.secondaryContainer else colors.surface)
                            .border(
                                width = SkeinSize.hairline,
                                color = if (isSelected) colors.primary else colors.outlineVariant,
                                shape = shape,
                            ).clickable(role = Role.RadioButton) { onPresetChange(entry) }
                            .semantics { selected = isSelected }
                            .testTag("settings_color_preset_${entry.name.lowercase()}")
                            .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(SWATCH_SIZE)
                                .clip(CircleShape)
                                .background(SkeinColors.presetSwatch(isDark, entry))
                                .border(SkeinSize.hairline, colors.outlineVariant, CircleShape),
                    )
                    Text(
                        text = presetLabel(entry),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (isSelected) colors.onSecondaryContainer else colors.onSurface,
                    )
                    if (isSelected) {
                        Icon(
                            painter = painterResource(SkeinIcons.Check),
                            contentDescription = null,
                            tint = colors.onSecondaryContainer,
                            modifier = Modifier.size(SkeinSize.iconChip),
                        )
                    }
                }
            }
        }
    }
}

/** Comfortable vs Compact row density for sidebar and list panes. */
@Composable
fun DensityRow(
    density: SkeinDensityMode,
    onDensityChange: (SkeinDensityMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = SkeinSpacing.space16, vertical = SkeinSpacing.space12),
    ) {
        Text(text = "List density", style = MaterialTheme.typography.bodyLarge)
        SkeinSegmentedControl(
            options = DENSITY_OPTIONS,
            selected = density,
            onSelect = onDensityChange,
            label = ::densityLabel,
            modifier = Modifier.padding(top = SkeinSpacing.space8),
        )
    }
}

/** Controls inline Knowledge & turn activity display inside conversations. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActivityLogModeRow(
    mode: ChatActivityDisplayMode,
    onModeChange: (ChatActivityDisplayMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = SkeinSpacing.space16, vertical = SkeinSpacing.space12),
    ) {
        Text(text = "Chat activity log", style = MaterialTheme.typography.bodyLarge)
        Text(
            text = activityModeDescription(mode),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = SkeinSpacing.space4),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
            verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space4),
            modifier = Modifier.padding(top = SkeinSpacing.space8),
        ) {
            ChatActivityDisplayMode.entries.forEach { entry ->
                SkeinFilterChip(
                    label = activityModeLabel(entry),
                    selected = entry == mode,
                    onClick = { onModeChange(entry) },
                    modifier = Modifier.testTag("settings_activity_mode_${entry.name.lowercase()}"),
                )
            }
        }
    }
}

private val SWATCH_SIZE = 12.dp
private val OPTIONS = listOf(SkeinThemeMode.SYSTEM, SkeinThemeMode.LIGHT, SkeinThemeMode.DARK)
private val DENSITY_OPTIONS = listOf(SkeinDensityMode.COMFORTABLE, SkeinDensityMode.COMPACT)

private fun labelOf(mode: SkeinThemeMode): String =
    when (mode) {
        SkeinThemeMode.SYSTEM -> "System"
        SkeinThemeMode.LIGHT -> "Light"
        SkeinThemeMode.DARK -> "Dark"
    }

private fun presetLabel(preset: SkeinColorPreset): String =
    when (preset) {
        SkeinColorPreset.ZINC -> "Zinc"
        SkeinColorPreset.CATPPUCCIN -> "Catppuccin"
        SkeinColorPreset.TOKYO_NIGHT -> "Tokyo Night"
        SkeinColorPreset.SOLARIZED -> "Solarized"
        SkeinColorPreset.ROSE_PINE -> "Rosé Pine"
    }

private fun densityLabel(density: SkeinDensityMode): String =
    when (density) {
        SkeinDensityMode.COMFORTABLE -> "Comfortable"
        SkeinDensityMode.COMPACT -> "Compact"
    }

private fun activityModeLabel(mode: ChatActivityDisplayMode): String =
    when (mode) {
        ChatActivityDisplayMode.SHOW_ALL -> "Show all"
        ChatActivityDisplayMode.HIDE_SUCCESSFUL -> "Errors only"
        ChatActivityDisplayMode.HIDE_ALL -> "Hidden"
        ChatActivityDisplayMode.ZEN -> "Zen"
    }

private fun activityModeDescription(mode: ChatActivityDisplayMode): String =
    when (mode) {
        ChatActivityDisplayMode.SHOW_ALL -> "Show expandable Knowledge and prompt steps above each reply."
        ChatActivityDisplayMode.HIDE_SUCCESSFUL -> "Only show inline activity when a step fails."
        ChatActivityDisplayMode.HIDE_ALL -> "Hide inline activity rows; inspect details in the Context panel."
        ChatActivityDisplayMode.ZEN -> "Minimal conversation view with inline activity hidden."
    }
