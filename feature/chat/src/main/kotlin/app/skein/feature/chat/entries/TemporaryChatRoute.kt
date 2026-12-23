package app.skein.feature.chat.entries

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinNotice
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.LocalSkeinColors
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.navigation.SkeinKey
import app.skein.feature.chat.AssistantBubble
import app.skein.feature.chat.ChatBottomBar
import app.skein.feature.chat.ChatModelIndicator
import app.skein.feature.shell.host.EntryAction
import app.skein.feature.shell.host.EntryTopBar
import app.skein.feature.shell.host.SkeinShellState
import app.skein.feature.shell.host.followById
import kotlinx.coroutines.launch

public const val TEMP_CHAT_ROUTE_TEST_TAG: String = "temp_chat_route"
public const val TEMP_CHAT_CLEAR_TEST_TAG: String = "temp_chat_clear"
public const val TEMP_CHAT_KNOWLEDGE_TEST_TAG: String = "temp_chat_knowledge_toggle"

/**
 * Memory-only Incognito / Temporary Chat destination (`skein-4v3c`).
 * Never creates a chat document, never persists messages, never touches
 * `SessionDraftStore`, and clears automatically when closed or locked.
 */
@Composable
internal fun TemporaryChatRoute(
    key: SkeinKey,
    shell: SkeinShellState,
    deps: ChatEntryDeps,
) {
    val controller = deps.tempChat
    if (controller == null) {
        Text(
            "Temporary chat is unavailable in this build.",
            Modifier.padding(SkeinSpacing.space16).testTag(ChatEntryTestTags.UNAVAILABLE),
        )
        return
    }
    val state by controller.state.collectAsState()
    val spaceId = shell.nav.space?.value ?: deps.defaultSpaceId
    val modelChoices =
        remember(deps.availableModels, state.selectedModelId) {
            val selectedId = state.selectedModelId
            if (selectedId != null && deps.availableModels.any { it.id == selectedId }) {
                deps.availableModels.map { it.copy(isSelected = it.id == selectedId) }
            } else {
                deps.availableModels
            }
        }
    val selectedModelName = modelChoices.firstOrNull { it.isSelected }?.displayName

    // Wipe ephemeral transcript whenever the user leaves this temporary route.
    DisposableEffect(controller, key) {
        onDispose { controller.clear() }
    }

    Column(Modifier.fillMaxSize().testTag(TEMP_CHAT_ROUTE_TEST_TAG)) {
        shell.EntryTopBar(
            key = key,
            title = "Temporary chat",
            subtitle = "Not saved · clears on close or lock",
        ) {
            if (state.messages.isNotEmpty() || state.isGenerating) {
                EntryAction(
                    icon = SkeinIcons.Delete,
                    label = "Clear temporary chat",
                    modifier = Modifier.testTag(TEMP_CHAT_CLEAR_TEST_TAG),
                ) {
                    controller.clear()
                }
            }
        }
        if (!deps.hasModel) {
            NoModelNotice(shell)
        }
        state.error?.let { err ->
            SkeinNotice(
                title = err,
                body = "Your temporary chat was not saved.",
                modifier = Modifier.padding(horizontal = SkeinSpacing.space16, vertical = SkeinSpacing.space8),
            )
        }
        if (state.messages.isEmpty() && !state.isGenerating) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(SkeinSpacing.space16),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier.widthIn(max = SkeinSize.readingMax).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                ) {
                    Text(
                        text = "Temporary chat",
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text =
                            "Nothing here is saved to your vault, history, or drafts. " +
                                "Closing this screen or locking Skein clears it immediately.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            val extColors = LocalSkeinColors.current
            val scope = rememberCoroutineScope()
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = SkeinSpacing.space16),
                verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space12),
            ) {
                items(state.messages, key = { it.id }) { msg ->
                    if (msg.role == app.skein.core.model.Role.USER) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Box(
                                modifier =
                                    Modifier
                                        .widthIn(max = 520.dp)
                                        .clip(MaterialTheme.shapes.medium)
                                        .background(extColors.userMessageContainer)
                                        .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
                            ) {
                                Text(
                                    text = msg.displayText,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = extColors.onUserMessage,
                                )
                            }
                        }
                    } else {
                        AssistantBubble(
                            message = msg,
                            isExcerptExpanded = { false },
                            onCitationTap = { citation ->
                                scope.launch { shell.followById(deps.repository, citation.docId) }
                            },
                            // Never allow saving note edits directly from an ephemeral session.
                            vaultRepository = null,
                            onOpenSource = { docId ->
                                scope.launch { shell.followById(deps.repository, docId) }
                            },
                        )
                    }
                }
                if (state.isGenerating) {
                    item(key = "temp-streaming") {
                        Text(
                            text = state.streamingText.ifEmpty { "Thinking…" },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(vertical = SkeinSpacing.space8),
                        )
                    }
                }
            }
        }
        if (deps.hasModel) {
            ChatBottomBar(
                isGenerating = state.isGenerating,
                onSend = { text -> controller.send(text, spaceId) },
                onCancel = { controller.stop() },
                wikilinkSuggest = { emptyList() },
                onAttach = { _, _, _ -> null },
                onCreateWikilink = {},
                onSlashCommand = { shell.openSearch("/") },
                composerState = null, // Never persist incognito drafts to SessionDraftStore.
                placeholder = "Ask without saving…",
                modifier = Modifier.fillMaxWidth(),
                controls = {
                    TempKnowledgeToggle(
                        checked = state.knowledgeEnabled,
                        enabled = !state.isGenerating,
                        onCheckedChange = controller::setKnowledgeEnabled,
                    )
                    ChatModelIndicator(
                        status = deps.modelStatus,
                        modifier = Modifier.weight(1f, fill = false),
                        compact = true,
                        selectedModelName = selectedModelName,
                        availableModels = modelChoices,
                        onSelectModel = if (modelChoices.isNotEmpty()) controller::setModelId else null,
                        onManageModels = deps.onManageModels,
                    )
                },
            )
        }
    }
}

@Composable
private fun TempKnowledgeToggle(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    val label = if (checked) "Knowledge on" else "Knowledge off"
    Box(
        modifier =
            Modifier
                .padding(end = SkeinSpacing.space4)
                .heightIn(min = SkeinSize.touchTarget)
                .testTag(TEMP_CHAT_KNOWLEDGE_TEST_TAG)
                .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
                .semantics {
                    stateDescription =
                        if (checked) "Read-only search of your notes" else "Model general knowledge only"
                },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier =
                Modifier
                    .height(32.dp)
                    .clip(shape)
                    .background(if (checked) colors.surfaceContainerHigh else Color.Transparent)
                    .border(SkeinSize.hairline, colors.outlineVariant, shape)
                    .padding(horizontal = SkeinSpacing.space8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
        ) {
            Icon(
                painter = painterResource(SkeinIcons.Context),
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(SkeinSize.iconChip),
            )
            Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, maxLines = 1)
        }
    }
}
