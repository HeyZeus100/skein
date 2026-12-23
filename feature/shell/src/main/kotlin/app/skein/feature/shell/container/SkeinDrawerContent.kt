// skein-xtov.24.6 (AL-07, UX Wave 3): the modal drawer's contents
// (ADAPTIVE_LAYOUT_SPEC.md §3.3, INFORMATION_ARCHITECTURE.md §3.4): the
// Space switcher (§8b, only ≥ 2 Spaces), New chat, "Search or run a
// command", the five destinations, then Chats grouped by date (§12.2)
// with the §8a ⋮ rule. [SkeinListRow] already owns that rule (⋮ only on
// the selected row, or a hovered/keyboard-focused one, with long-press and
// TalkBack custom actions everywhere) — this file just feeds it
// Rename/Delete as [app.skein.core.designsystem.components.SkeinAction]s.
package app.skein.feature.shell.container

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import app.skein.core.designsystem.components.SkeinAction
import app.skein.core.designsystem.components.SkeinListRow
import app.skein.core.designsystem.components.SkeinSectionHeader
import app.skein.core.designsystem.components.skeinFocusRing
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import java.time.ZoneId

/**
 * Drawer contents, top to bottom (spec §3.3): the Space switcher, `[✎ New
 * chat]`, `⌕ Search or run a command`, the destinations, then `Chats`
 * grouped Today / Yesterday / Previous 7 days / Previous 30 days / by
 * month.
 *
 * [onSearch] and every destination/history-row callback are the caller's
 * (typically wrapped by [SkeinNavigationContainer] to also close the
 * drawer) — this composable only renders.
 */
@Composable
fun SkeinDrawerContent(
    destination: SkeinDestination,
    onNavigate: (SkeinDestination) -> Unit,
    onNewChat: () -> Unit,
    onSearch: () -> Unit,
    history: List<ChatHistoryItem>,
    spaces: List<SkeinSpace>,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
    now: () -> Long = System::currentTimeMillis,
) {
    // ponytail: re-groups on every `history` change but not on a bare clock
    // tick, so a day boundary crossed while the drawer stays open (rare)
    // waits for the next history change to move a row from "Today" to
    // "Yesterday". Re-key on a coarser clock (e.g. the current LocalDate)
    // if that turns out to matter.
    val groups = groupChatHistory(history, now(), zone)
    // T3 Code's shape: the sidebar is the list of chats. Where to go (Knowledge, Graph, Models,
    // Settings) is a compact row pinned to the bottom, always in reach and never pushing chats down.
    Column(modifier = modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
            item(key = "space-switcher") {
                SkeinSpaceSwitcher(spaces, Modifier.padding(top = SkeinSpacing.space8))
            }
            item(key = "new-chat") {
                OutlinedButton(
                    onClick = onNewChat,
                    shape = MaterialTheme.shapes.small,
                    border = BorderStroke(SkeinSize.hairline, MaterialTheme.colorScheme.outlineVariant),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8)
                            .skeinFocusRing(),
                ) {
                    Icon(
                        painter = painterResource(SkeinIcons.NewChat),
                        contentDescription = null,
                        modifier = Modifier.size(SkeinSize.iconStandard),
                    )
                    Text(" New chat", modifier = Modifier.padding(start = SkeinSpacing.space8))
                }
            }
            item(key = "search") {
                SkeinListRow(
                    title = "Search or run a command",
                    leadingIcon = SkeinIcons.Search,
                    onClick = onSearch,
                )
            }
            groups.forEach { group ->
                item(key = "group-${group.label}") { SkeinSectionHeader(group.label) }
                items(group.items, key = { it.id }) { row -> ChatHistoryRow(row) }
            }
        }
        HorizontalDivider(thickness = SkeinSize.hairline, color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .padding(horizontal = SkeinSpacing.space4, vertical = SkeinSpacing.space4),
        ) {
            SkeinDestination.entries.forEach { d ->
                // Wider cells for longer names, so "Knowledge" is never cut short.
                val share =
                    d.label.length
                        .coerceAtLeast(MIN_LABEL_SHARE)
                        .toFloat()
                DrawerDestination(d, selected = d == destination, onClick = { onNavigate(d) }, Modifier.weight(share))
            }
        }
    }
}

/** One destination in the sidebar's bottom row: an icon over a short label. */
@Composable
private fun DrawerDestination(
    destination: SkeinDestination,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val tint = if (selected) colors.onSurface else colors.onSurfaceVariant
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier =
            modifier
                .heightIn(min = SkeinSize.rowOneLine)
                .clip(MaterialTheme.shapes.small)
                .background(if (selected) colors.surfaceContainerHigh else Color.Transparent)
                .selectable(selected = selected, role = Role.Tab, onClick = onClick)
                .skeinFocusRing()
                .padding(vertical = SkeinSpacing.space4),
    ) {
        Icon(
            painter = painterResource(if (selected) destination.iconSelected else destination.icon),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(SkeinSize.iconStandard),
        )
        Text(
            text = destination.label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun ChatHistoryRow(
    item: ChatHistoryItem,
    modifier: Modifier = Modifier,
) {
    SkeinListRow(
        title = item.title,
        onClick = item.onOpen,
        modifier = modifier,
        supportingText = item.preview,
        trailingMeta = if (item.isAnswering) "Answering…" else item.timeLabel,
        selected = item.isSelected,
        menuActions =
            listOfNotNull(
                item.onRename?.let { SkeinAction(label = "Rename…", icon = SkeinIcons.Rename, onClick = it) },
                item.onDelete?.let {
                    SkeinAction(
                        label = "Delete…",
                        icon = SkeinIcons.Delete,
                        destructive = true,
                        enabled = item.deleteDisabledReason == null,
                        supportingText = item.deleteDisabledReason,
                        onClick = it,
                    )
                },
            ),
    )
}

private const val MIN_LABEL_SHARE = 6
