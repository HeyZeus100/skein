package app.skein.feature.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinTextButton
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.DocId
import app.skein.core.model.Document
import app.skein.core.model.Retrieved
import app.skein.feature.shell.host.entryBottomPadding

public const val CONTEXT_GAUGE_TEST_TAG: String = "app.skein.feature.chat.ContextGauge"
public const val COMPACT_THREAD_BUTTON_TEST_TAG: String = "app.skein.feature.chat.CompactThreadButton"

public enum class RightPanelTab(
    public val label: String,
) {
    CONTEXT("Context"),
    ACTIVITY("Activity"),
    NOTES("Notes"),
}

public fun rightPanelTabTestTag(tab: RightPanelTab): String = "app.skein.feature.chat.RightPanelTab.${tab.name}"

/**
 * T3 Code-style multi-tab right panel for the Fold inner screen & inspector sheet:
 * switches cleanly between Context (sources & Knowledge toggle), Activity (turn
 * retrieval steps & timings), and Notes (Space notes beside chat).
 */
@Composable
internal fun ChatRightPanel(
    items: List<Retrieved>,
    activitySteps: List<TurnActivityStep>,
    spaceNotes: List<Document>,
    onOpenSource: (DocId) -> Unit,
    knowledgeEnabled: Boolean,
    hasTurn: Boolean,
    scrollState: ScrollState,
    knowledgeChangePending: Boolean,
    knowledgeChangeFailed: Boolean,
    onKnowledgeChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    contextTokensUsed: Int? = null,
    contextLength: Int? = null,
    onCompactChat: (() -> Unit)? = null,
    onOpenBeside: ((DocId) -> Unit)? = null,
) {
    var selectedTab by remember { mutableStateOf(RightPanelTab.CONTEXT) }
    val colors = MaterialTheme.colorScheme

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space4),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
        ) {
            RightPanelTab.entries.forEach { tab ->
                val selected = tab == selectedTab
                val countSuffix =
                    when (tab) {
                        RightPanelTab.ACTIVITY -> if (activitySteps.isNotEmpty()) " (${activitySteps.size})" else ""
                        RightPanelTab.NOTES -> if (spaceNotes.isNotEmpty()) " (${spaceNotes.size})" else ""
                        RightPanelTab.CONTEXT -> ""
                    }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier =
                        Modifier
                            .weight(1f)
                            .heightIn(min = 36.dp)
                            .clip(MaterialTheme.shapes.small)
                            .background(if (selected) colors.surfaceContainerHigh else Color.Transparent)
                            .selectable(selected = selected, role = Role.Tab) { selectedTab = tab }
                            .testTag(rightPanelTabTestTag(tab))
                            .padding(horizontal = SkeinSpacing.space8, vertical = 6.dp),
                ) {
                    Text(
                        text = "${tab.label}$countSuffix",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
        when (selectedTab) {
            RightPanelTab.CONTEXT ->
                Column(Modifier.fillMaxWidth().weight(1f)) {
                    if (contextTokensUsed != null && contextLength != null && contextLength > 0) {
                        ContextUsageGauge(
                            usedTokens = contextTokensUsed,
                            maxTokens = contextLength,
                            onCompactChat = onCompactChat,
                        )
                        HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
                    }
                    ContextPanel(
                        items = items,
                        onOpenSource = onOpenSource,
                        knowledgeEnabled = knowledgeEnabled,
                        hasTurn = hasTurn,
                        scrollState = scrollState,
                        knowledgeChangePending = knowledgeChangePending,
                        knowledgeChangeFailed = knowledgeChangeFailed,
                        onKnowledgeChange = onKnowledgeChange,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
            RightPanelTab.ACTIVITY ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                            .padding(entryBottomPadding())
                            .padding(SkeinSpacing.space12),
                ) {
                    Text("Turn activity", style = MaterialTheme.typography.titleSmall)
                    if (activitySteps.isEmpty()) {
                        Text(
                            "Retrieval and preparation steps appear here after a reply in this session.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        activitySteps.forEach { step ->
                            Column(
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                modifier = Modifier.fillMaxWidth().padding(vertical = SkeinSpacing.space4),
                            ) {
                                Text(
                                    text = "${step.label} · ${step.durationMs}ms",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (step.succeeded) colors.onSurface else colors.error,
                                )
                                Text(
                                    text = step.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                                if (step.sources.isNotEmpty()) {
                                    Text(
                                        text = step.sources.joinToString(", "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                            HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
                        }
                    }
                }
            RightPanelTab.NOTES ->
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                            .padding(entryBottomPadding())
                            .padding(SkeinSpacing.space12),
                ) {
                    Text("Space notes", style = MaterialTheme.typography.titleSmall)
                    if (spaceNotes.isEmpty()) {
                        Text(
                            "No notes in this Space yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = SkeinSpacing.space8),
                        )
                    } else {
                        spaceNotes.forEachIndexed { index, note ->
                            if (index >
                                0
                            ) {
                                HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clickable(role = Role.Button) { onOpenSource(note.id) }
                                        .padding(vertical = SkeinSpacing.space8),
                            ) {
                                Icon(
                                    painter = painterResource(SkeinIcons.Note),
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(SkeinSize.iconChip),
                                )
                                Text(
                                    text = note.title.ifBlank { "Untitled" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (onOpenBeside != null) {
                                    IconButton(onClick = { onOpenBeside(note.id) }) {
                                        Icon(
                                            painter = painterResource(SkeinIcons.Split),
                                            contentDescription = "Open ${note.title.ifBlank { "note" }} beside chat",
                                            tint = colors.onSurfaceVariant,
                                            modifier = Modifier.size(SkeinSize.iconChip),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
        }
    }
}

/** Deterministic, zero-animation context window usage meter with one-tap `/compact` action. */
@Composable
internal fun ContextUsageGauge(
    usedTokens: Int,
    maxTokens: Int,
    onCompactChat: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val ratio = (usedTokens.toFloat() / maxTokens.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    val percent = (ratio * 100f).toInt()
    val barColor = if (percent >= 80) colors.error else colors.primary
    val shape = MaterialTheme.shapes.extraSmall

    Column(
        verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space4),
        modifier =
            modifier
                .fillMaxWidth()
                .testTag(CONTEXT_GAUGE_TEST_TAG)
                .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "Context · ${formatTokenCount(usedTokens)} / ${formatTokenCount(maxTokens)} ($percent%)",
                style = MaterialTheme.typography.labelMedium,
                color = if (percent >= 80) colors.error else colors.onSurfaceVariant,
            )
            if (onCompactChat != null) {
                SkeinTextButton(
                    onClick = onCompactChat,
                    modifier = Modifier.testTag(COMPACT_THREAD_BUTTON_TEST_TAG),
                ) {
                    Text("Compact")
                }
            }
        }
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(shape)
                    .background(colors.surfaceContainerHigh)
                    .border(SkeinSize.hairline, colors.outlineVariant, shape),
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth(ratio.coerceAtLeast(0.02f))
                        .fillMaxHeight()
                        .background(barColor),
            )
        }
    }
}

internal fun formatTokenCount(tokens: Int): String =
    if (tokens >= 1_000) {
        val tenths = (tokens + 50) / 100
        "${tenths / 10}.${tenths % 10}k"
    } else {
        tokens.toString()
    }
