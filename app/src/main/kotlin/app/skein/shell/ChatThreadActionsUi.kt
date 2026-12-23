package app.skein.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import app.skein.core.designsystem.components.LocalSkeinWindowActive
import app.skein.core.designsystem.components.SkeinRenameDialog
import app.skein.core.model.DocId
import app.skein.core.model.DocumentTitles
import app.skein.core.model.VaultRepository
import app.skein.feature.chat.ChatThreadMetadata
import app.skein.feature.chat.entries.ChatSnoozeDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Stable
internal class ChatThreadActionsState(
    private val repository: VaultRepository,
    private val scope: CoroutineScope,
) {
    internal data class RenameTarget(
        val id: DocId,
        val currentTitle: String,
    )

    internal data class SnoozeTarget(
        val id: DocId,
        val currentTitle: String,
        val isSnoozed: Boolean,
    )

    var renameTarget: RenameTarget? by mutableStateOf(null)
        private set

    var snoozeTarget: SnoozeTarget? by mutableStateOf(null)
        private set

    private var renameLookupJob: Job? = null
    private var snoozeLookupJob: Job? = null

    fun requestRename(chatId: DocId) {
        renameLookupJob?.cancel()
        renameLookupJob =
            scope.launch {
                val doc =
                    try {
                        repository.getDocument(chatId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    } ?: return@launch
                renameTarget = RenameTarget(id = doc.id, currentTitle = doc.title)
            }
    }

    fun requestSnooze(chatId: DocId) {
        snoozeLookupJob?.cancel()
        snoozeLookupJob =
            scope.launch {
                val doc =
                    try {
                        repository.getDocument(chatId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    } ?: return@launch
                val snoozed = ChatThreadMetadata.isSnoozed(doc, System.currentTimeMillis())
                snoozeTarget =
                    SnoozeTarget(
                        id = doc.id,
                        currentTitle = doc.title.ifBlank { "Untitled chat" },
                        isSnoozed = snoozed,
                    )
            }
    }

    fun confirmRename(newTitle: String) {
        val target = renameTarget ?: return
        renameTarget = null
        scope.launch {
            try {
                repository.renameDocument(target.id, DocumentTitles.normalize(newTitle))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep quiet if vault locked concurrently.
            }
        }
    }

    fun confirmSnooze(untilMillis: Long?) {
        val target = snoozeTarget ?: return
        snoozeTarget = null
        scope.launch {
            try {
                ChatThreadMetadata.setSnoozedUntil(repository, target.id, untilMillis)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep quiet if vault locked concurrently.
            }
        }
    }

    fun dismissRename() {
        renameTarget = null
    }

    fun dismissSnooze() {
        snoozeTarget = null
    }
}

@Composable
internal fun rememberChatThreadActions(repository: VaultRepository): ChatThreadActionsState {
    val scope = rememberCoroutineScope()
    return remember(repository, scope) { ChatThreadActionsState(repository, scope) }
}

/** Hosted inside `SkeinShellHost`'s overlay so dialogs inherit safe Fold partitions. */
@Composable
internal fun ChatThreadActionsUi(state: ChatThreadActionsState) {
    if (!LocalSkeinWindowActive.current) return
    state.renameTarget?.let { target ->
        SkeinRenameDialog(
            title = "Rename chat",
            initialName = target.currentTitle,
            onConfirm = state::confirmRename,
            onDismiss = state::dismissRename,
        )
    }
    state.snoozeTarget?.let { target ->
        ChatSnoozeDialog(
            chatTitle = target.currentTitle,
            isSnoozed = target.isSnoozed,
            onSnoozeUntil = state::confirmSnooze,
            onDismiss = state::dismissSnooze,
        )
    }
}
