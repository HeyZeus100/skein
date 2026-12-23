package app.skein.feature.chat.entries

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import app.skein.core.designsystem.components.SkeinDropdownMenu
import app.skein.core.designsystem.components.rememberSkeinMenuAnchor
import app.skein.core.designsystem.components.skeinMenuAnchor
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.model.DocId
import app.skein.feature.chat.ChatTurnController
import app.skein.feature.chat.ChatTurnState
import app.skein.feature.shell.host.EntryAction

internal const val CHAT_DELETE_BUSY_REASON = "Stop the answer to delete this chat."

internal fun chatDeleteDisabledReason(turn: ChatTurnState?): String? =
    when (turn) {
        ChatTurnState.Queued, is ChatTurnState.Thinking, is ChatTurnState.Streaming -> CHAT_DELETE_BUSY_REASON
        null, ChatTurnState.Done, is ChatTurnState.Interrupted, is ChatTurnState.Failed -> null
    }

@Composable
internal fun rememberChatDeleteDisabledReason(
    turns: ChatTurnController?,
    chatId: DocId,
): String? {
    val state = remember(turns, chatId) { turns?.state(chatId) }?.collectAsState()
    return chatDeleteDisabledReason(state?.value?.turn)
}

/** Check again at activation: an answer may have queued while the menu was open. */
internal fun requestChatDelete(
    chatId: DocId,
    turns: ChatTurnController?,
    request: (DocId) -> Unit,
) {
    if (chatDeleteDisabledReason(turns?.state(chatId)?.value?.turn) == null) request(chatId)
}

/** Stored chat overflow menu: Side chat, Find, Fork, Branch tree, Compact, Pin/Unpin, Archive/Unarchive, Rename, Snooze, and Delete. */
@Composable
internal fun ChatDeleteMenu(
    disabledReason: String?,
    onDelete: () -> Unit,
    isPinned: Boolean = false,
    isArchived: Boolean = false,
    isSnoozed: Boolean = false,
    onSideChat: (() -> Unit)? = null,
    onFindInChat: (() -> Unit)? = null,
    onForkChat: (() -> Unit)? = null,
    onShowBranches: (() -> Unit)? = null,
    onCompactChat: (() -> Unit)? = null,
    onRename: (() -> Unit)? = null,
    onSnooze: (() -> Unit)? = null,
    onTogglePin: (() -> Unit)? = null,
    onToggleArchive: (() -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    val anchor = rememberSkeinMenuAnchor()
    val enabled = disabledReason == null
    val deleteColor =
        if (enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    val hasPrimaryActions =
        onSideChat != null ||
            onFindInChat != null ||
            onForkChat != null ||
            onShowBranches != null ||
            onCompactChat != null ||
            onRename != null ||
            onSnooze != null ||
            onTogglePin != null ||
            onToggleArchive != null
    Box(Modifier.skeinMenuAnchor(anchor)) {
        EntryAction(SkeinIcons.More, "Chat options", Modifier.testTag(ChatEntryTestTags.DELETE_MENU)) {
            expanded = true
        }
        SkeinDropdownMenu(expanded, { expanded = false }, anchor.boundsInWindow) {
            onSideChat?.let { openSide ->
                DropdownMenuItem(
                    text = { Text("Side chat", style = MaterialTheme.typography.bodyLarge) },
                    leadingIcon = { Icon(painterResource(SkeinIcons.Chat), contentDescription = null) },
                    onClick = {
                        expanded = false
                        openSide()
                    },
                )
            }
            onFindInChat?.let { find ->
                DropdownMenuItem(
                    text = { Text("Find in chat", style = MaterialTheme.typography.bodyLarge) },
                    leadingIcon = { Icon(painterResource(SkeinIcons.Search), contentDescription = null) },
                    onClick = {
                        expanded = false
                        find()
                    },
                )
            }
            onForkChat?.let { fork ->
                DropdownMenuItem(
                    text = { Text("Branch chat", style = MaterialTheme.typography.bodyLarge) },
                    leadingIcon = { Icon(painterResource(SkeinIcons.NewChat), contentDescription = null) },
                    onClick = {
                        expanded = false
                        fork()
                    },
                )
            }
            onShowBranches?.let { showBranches ->
                DropdownMenuItem(
                    text = { Text("Branch tree", style = MaterialTheme.typography.bodyLarge) },
                    leadingIcon = { Icon(painterResource(SkeinIcons.Graph), contentDescription = null) },
                    onClick = {
                        expanded = false
                        showBranches()
                    },
                )
            }
            onCompactChat?.let { compact ->
                DropdownMenuItem(
                    text = { Text("Compact thread", style = MaterialTheme.typography.bodyLarge) },
                    leadingIcon = { Icon(painterResource(SkeinIcons.Context), contentDescription = null) },
                    onClick = {
                        expanded = false
                        compact()
                    },
                )
            }
            onRename?.let { rename ->
                DropdownMenuItem(
                    text = { Text("Rename…", style = MaterialTheme.typography.bodyLarge) },
                    leadingIcon = { Icon(painterResource(SkeinIcons.Rename), contentDescription = null) },
                    onClick = {
                        expanded = false
                        rename()
                    },
                )
            }
            onTogglePin?.let { toggle ->
                DropdownMenuItem(
                    text = {
                        Text(
                            if (isPinned) "Unpin" else "Pin",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    },
                    leadingIcon = { Icon(painterResource(SkeinIcons.Pin), contentDescription = null) },
                    onClick = {
                        expanded = false
                        toggle()
                    },
                )
            }
            onSnooze?.let { snooze ->
                DropdownMenuItem(
                    text = {
                        Text(
                            if (isSnoozed) "Wake thread" else "Snooze…",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    },
                    leadingIcon = { Icon(painterResource(SkeinIcons.Retry), contentDescription = null) },
                    onClick = {
                        expanded = false
                        snooze()
                    },
                )
            }
            onToggleArchive?.let { toggle ->
                DropdownMenuItem(
                    text = {
                        Text(
                            if (isArchived) "Unarchive" else "Archive",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            painterResource(if (isArchived) SkeinIcons.Retry else SkeinIcons.Check),
                            contentDescription = null,
                        )
                    },
                    onClick = {
                        expanded = false
                        toggle()
                    },
                )
            }
            if (hasPrimaryActions) {
                HorizontalDivider(thickness = SkeinSize.hairline, color = MaterialTheme.colorScheme.outlineVariant)
            }
            DropdownMenuItem(
                text = {
                    Column {
                        Text("Delete…", style = MaterialTheme.typography.bodyLarge, color = deleteColor)
                        disabledReason?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                enabled = enabled,
                leadingIcon = {
                    Icon(painterResource(SkeinIcons.Delete), contentDescription = null, tint = deleteColor)
                },
                onClick = {
                    expanded = false
                    onDelete()
                },
            )
        }
    }
}
