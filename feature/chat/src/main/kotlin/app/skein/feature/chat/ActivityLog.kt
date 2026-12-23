package app.skein.feature.chat

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.ChatActivityDisplayMode
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing

public const val ACTIVITY_SUMMARY_TEST_TAG: String = "app.skein.feature.chat.ActivitySummary"
public const val ACTIVITY_DETAILS_TEST_TAG: String = "app.skein.feature.chat.ActivityDetails"

/**
 * One observable step executed while preparing a chat turn (e.g., Knowledge search,
 * `@` thread reference resolution, prompt budgeting). Contains titles/counts/timings only.
 */
public data class TurnActivityStep(
    val label: String,
    val detail: String,
    val durationMs: Long = 0L,
    val succeeded: Boolean = true,
    val sources: List<String> = emptyList(),
)

/** Filters [steps] according to T3 Code's activity display mode (`docs/user/activity-log.md`). */
public fun visibleActivitySteps(
    steps: List<TurnActivityStep>,
    mode: ChatActivityDisplayMode,
): List<TurnActivityStep> =
    when (mode) {
        ChatActivityDisplayMode.SHOW_ALL -> steps
        ChatActivityDisplayMode.HIDE_SUCCESSFUL -> steps.filterNot { it.succeeded }
        ChatActivityDisplayMode.HIDE_ALL, ChatActivityDisplayMode.ZEN -> emptyList()
    }

/**
 * Quiet, flat, collapsible summary row for the turn's retrieval/preparation steps.
 * Collapsed by default (T3 Code style): shows a single concise line; tapping expands
 * each step, its duration, and any source titles used.
 */
@Composable
internal fun ActivitySummaryRow(
    steps: List<TurnActivityStep>,
    mode: ChatActivityDisplayMode,
    modifier: Modifier = Modifier,
) {
    val visible = visibleActivitySteps(steps, mode)
    if (visible.isEmpty()) return
    var expanded by remember(visible) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    val totalMs = visible.sumOf { it.durationMs }
    val summary =
        if (visible.size == 1) {
            val only = visible.single()
            if (only.detail.isBlank()) only.label else "${only.label} · ${only.detail}"
        } else {
            "${visible.size} steps · ${visible.first().detail}"
        }
    val durationSuffix = if (totalMs > 0L) " (${totalMs}ms)" else ""
    val hasFailure = visible.any { !it.succeeded }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .border(SkeinSize.hairline, colors.outlineVariant, shape),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .testTag(ACTIVITY_SUMMARY_TEST_TAG)
                    .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                    .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
        ) {
            Icon(
                painter = painterResource(SkeinIcons.Expand),
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(16.dp).rotate(if (expanded) 90f else 0f),
            )
            Icon(
                painter = painterResource(if (hasFailure) SkeinIcons.ActivityFailed else SkeinIcons.Sources),
                contentDescription = null,
                tint = if (hasFailure) colors.error else colors.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "$summary$durationSuffix",
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (expanded) {
            Column(
                verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space4),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag(ACTIVITY_DETAILS_TEST_TAG)
                        .padding(
                            start = SkeinSpacing.space16,
                            end = SkeinSpacing.space12,
                            bottom = SkeinSpacing.space8,
                        ),
            ) {
                visible.forEach { step ->
                    val stepTiming = if (step.durationMs > 0L) " · ${step.durationMs}ms" else ""
                    Text(
                        text = "${step.label}: ${step.detail}$stepTiming",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (step.succeeded) colors.onSurface else colors.error,
                    )
                    if (step.sources.isNotEmpty()) {
                        Text(
                            text = step.sources.joinToString(", "),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
