package app.skein.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.skein.core.designsystem.components.SkeinTonalButton
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.DocId
import app.skein.core.model.PersonaId
import app.skein.core.model.Role
import app.skein.core.model.VaultRepository
import app.skein.feature.editor.autocomplete.Suggestion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

public const val SIDE_CHAT_PANEL_TEST_TAG: String = "app.skein.feature.chat.SideChatPanel"
public const val SIDE_CHAT_ADD_TO_CHAT_TEST_TAG: String = "app.skein.feature.chat.SideChatAddToChat"
public const val SIDE_CHAT_CLOSE_TEST_TAG: String = "app.skein.feature.chat.SideChatClose"

/**
 * T3 Code-style side chat dialog anchored to a parent conversation:
 * runs through the real local [SendPipeline] and encrypted [VaultRepository],
 * stays hidden from the main sidebar, offers one-tap "Add to chat" to bring
 * the answer back into the parent composer, and deletes itself if closed unused.
 */
@Composable
public fun SideChatDialog(
    sideChatId: DocId,
    vaultRepository: VaultRepository,
    sendPipeline: SendPipeline,
    onOpenSource: (DocId) -> Unit,
    onAddToParent: (String) -> Unit,
    onDismiss: () -> Unit,
    turnController: ChatTurnController? = null,
    modelStatus: ChatModelStatus = ChatModelStatus.Unavailable,
    cleanupScope: CoroutineScope? = null,
    selectedModelName: String? = null,
    availableModels: List<ChatModelChoice> = emptyList(),
    onManageModels: (() -> Unit)? = null,
    spaceId: PersonaId? = null,
) {
    val messages by remember(vaultRepository, sideChatId) {
        vaultRepository.observeMessages(sideChatId)
    }.collectAsState(emptyList())
    val lastAssistantText =
        messages
            .lastOrNull { it.role == Role.ASSISTANT }
            ?.let { stripInterruptedMarker(it.contentMd).trim() }
            ?.takeIf { it.isNotEmpty() }

    val closeAndCleanup = {
        cleanupScope?.launch {
            try {
                ChatBranching.deleteIfUnusedSideChat(vaultRepository, sideChatId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort cleanup of empty side chat.
            }
        }
        onDismiss()
    }

    Dialog(
        onDismissRequest = closeAndCleanup,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Surface(
            modifier =
                Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(SkeinSpacing.space12)
                    .testTag(SIDE_CHAT_PANEL_TEST_TAG),
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(SkeinSize.hairline, MaterialTheme.colorScheme.outlineVariant),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
                ) {
                    Icon(
                        painter = painterResource(SkeinIcons.Chat),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(SkeinSize.iconStandard),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Side chat",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Hidden from sidebar · encrypted in vault",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (lastAssistantText != null) {
                        SkeinTonalButton(
                            onClick = {
                                onAddToParent(lastAssistantText)
                                onDismiss()
                            },
                            modifier = Modifier.testTag(SIDE_CHAT_ADD_TO_CHAT_TEST_TAG),
                        ) {
                            Text("Add to chat")
                        }
                    }
                    IconButton(
                        onClick = closeAndCleanup,
                        modifier = Modifier.testTag(SIDE_CHAT_CLOSE_TEST_TAG),
                    ) {
                        Icon(
                            painter = painterResource(SkeinIcons.Close),
                            contentDescription = "Close side chat",
                            modifier = Modifier.size(SkeinSize.iconStandard),
                        )
                    }
                }
                HorizontalDivider(thickness = SkeinSize.hairline, color = MaterialTheme.colorScheme.outlineVariant)
                ChatScreen(
                    docId = sideChatId,
                    vaultRepository = vaultRepository,
                    sendPipeline = sendPipeline,
                    onOpenSource = onOpenSource,
                    wikilinkSuggest = { query -> vaultRepository.searchTitles(query).map { Suggestion(it.title) } },
                    turnController = turnController,
                    modelStatus = modelStatus,
                    selectedModelName = selectedModelName,
                    availableModels = availableModels,
                    onManageModels = onManageModels,
                    spaceId = spaceId,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}
