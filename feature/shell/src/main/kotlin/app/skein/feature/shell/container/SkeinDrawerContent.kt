// skein-xtov.24.6 (AL-07, UX Wave 3): the modal drawer's contents
// (ADAPTIVE_LAYOUT_SPEC.md §3.3, INFORMATION_ARCHITECTURE.md §3.4): the
// Space switcher (§8b, only ≥ 2 Spaces), New chat, "Search or run a
// command", Chats grouped into Pinned / Space folders (or date buckets when
// there is one Space) / collapsible Archived, and the five destinations as a
// compact footer row pinned to the bottom.
package app.skein.feature.shell.container

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import app.skein.core.designsystem.components.SkeinAction
import app.skein.core.designsystem.components.SkeinListRow
import app.skein.core.designsystem.components.SkeinOutlinedButton
import app.skein.core.designsystem.components.SkeinSectionHeader
import app.skein.core.designsystem.components.skeinFocusRing
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import java.time.ZoneId

/**
 * Drawer contents, top to bottom: Space switcher (when ≥2 Spaces), `[✎ New chat]`,
 * `⌕ Search or run a command`, Pinned / Space-grouped (or date-grouped) /
 * Archived chats, and the five destinations pinned to the bottom.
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
    val groups =
        groupChatHistory(
            items = history,
            nowMillis = now(),
            zone = zone,
            groupBySpace = spaces.size > 1,
        )
    // Composition-only collapse overrides (never in saved-state Bundles so Space names never leak).
    var collapsedOverrides by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }

    // T3 Code's shape: the sidebar is the list of chats. Where to go (Knowledge, Graph, Models,
    // Settings) is a compact row pinned to the bottom, always in reach and never pushing chats down.
    Column(modifier = modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
            item(key = "space-switcher") {
                SkeinSpaceSwitcher(spaces, Modifier.padding(top = SkeinSpacing.space8))
            }
            item(key = "new-chat") {
                SkeinOutlinedButton(
                    onClick = onNewChat,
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
                val collapsed = collapsedOverrides[group.id] ?: group.defaultCollapsed
                item(key = "group-${group.id}") {
                    ChatHistoryGroupHeader(
                        group = group,
                        collapsed = collapsed,
                        onToggle = {
                            collapsedOverrides = collapsedOverrides + (group.id to !collapsed)
                        },
                    )
                }
                if (!collapsed) {
                    items(group.items, key = { it.id }) { row -> ChatHistoryRow(row) }
                }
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

/**
 * Group header shared by [SkeinDrawerContent] and `ConversationsPane`: static
 * [SkeinSectionHeader] for chronological date buckets, or a quiet collapsible
 * folder row (chevron + label + count) for Pinned, Space folders, and Archived.
 */
@Composable
fun ChatHistoryGroupHeader(
    group: ChatHistoryGroup,
    collapsed: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!group.collapsible) {
        SkeinSectionHeader(group.label, modifier = modifier)
        return
    }
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = SkeinSize.touchTarget)
                .clip(MaterialTheme.shapes.small)
                .clickable(role = Role.Button, onClick = onToggle)
                .skeinFocusRing()
                .testTag(chatHistoryGroupTestTag(group.id))
                .semantics {
                    heading()
                    stateDescription = if (collapsed) "Collapsed" else "Expanded"
                }.padding(horizontal = SkeinSpacing.space16, vertical = SkeinSpacing.space8),
    ) {
        Icon(
            painter = painterResource(SkeinIcons.Expand),
            contentDescription = null,
            tint = colors.onSurfaceVariant,
            modifier =
                Modifier
                    .size(SkeinSize.iconChip)
                    .rotate(if (collapsed) 0f else EXPANDED_CHEVRON_DEGREES),
        )
        Text(
            text = group.label,
            style = MaterialTheme.typography.titleSmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = SkeinSpacing.space8).weight(1f),
        )
        if (collapsed ||
            group.kind == ChatHistoryGroupKind.ARCHIVED ||
            group.kind == ChatHistoryGroupKind.SNOOZED
        ) {
            Spacer(Modifier.size(SkeinSpacing.space8))
            Text(
                text = group.items.size.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

fun chatHistoryGroupTestTag(groupId: String): String = "skein_chat_group_$groupId"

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
    val trailingStatus =
        when {
            item.isAnswering -> "Answering…"
            item.needsApproval -> "Review"
            else -> item.timeLabel
        }
    SkeinListRow(
        title = item.title,
        onClick = item.onOpen,
        modifier = modifier,
        leadingIcon = if (item.isPinned) SkeinIcons.Pin else null,
        supportingText = item.preview,
        trailingMeta = trailingStatus,
        selected = item.isSelected,
        menuActions =
            listOfNotNull(
                item.onShowBranches
                    ?.takeIf { item.branchCount > 0 || item.isBranch }
                    ?.let {
                        SkeinAction(
                            label = "Branch tree",
                            icon = SkeinIcons.Graph,
                            onClick = it,
                        )
                    },
                item.onTogglePin?.let {
                    SkeinAction(
                        label = if (item.isPinned) "Unpin" else "Pin",
                        icon = SkeinIcons.Pin,
                        onClick = it,
                    )
                },
                item.onSnooze?.let {
                    SkeinAction(
                        label = if (item.isSnoozed) "Wake thread" else "Snooze…",
                        icon = SkeinIcons.Retry,
                        onClick = it,
                    )
                },
                item.onToggleArchive?.let {
                    SkeinAction(
                        label = if (item.isArchived) "Unarchive" else "Archive",
                        icon = if (item.isArchived) SkeinIcons.Retry else SkeinIcons.Check,
                        onClick = it,
                    )
                },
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
private const val EXPANDED_CHEVRON_DEGREES = 90f
