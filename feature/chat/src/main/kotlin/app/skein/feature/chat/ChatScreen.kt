// skein-6as (E6.I8). `ChatScreen(docId)` — spec §8.4: message list, error
// banner, bottom bar, under the host's own top bar. Ties `ChatViewModel` to the
// Composables in this module; owns no business logic of its own.
package app.skein.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinAction
import app.skein.core.designsystem.components.SkeinButton
import app.skein.core.designsystem.components.SkeinDropdownMenu
import app.skein.core.designsystem.components.SkeinNotice
import app.skein.core.designsystem.components.rememberSkeinMenuAnchor
import app.skein.core.designsystem.components.skeinMenuAnchor
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.DocId
import app.skein.core.model.DocumentKind
import app.skein.core.model.ImportService
import app.skein.core.model.NewDocument
import app.skein.core.model.PersonaId
import app.skein.core.model.VaultRepository
import app.skein.feature.chat.drafts.DraftComposerState
import app.skein.feature.chat.drafts.DraftLoadState
import app.skein.feature.editor.autocomplete.Suggestion
import app.skein.feature.shell.host.entryBottomObstruction
import kotlinx.coroutines.launch

public const val CHAT_SCREEN_TEST_TAG: String = "app.skein.feature.chat.ChatScreen"
public const val ERROR_BANNER_TEST_TAG: String = "app.skein.feature.chat.ErrorBanner"
public const val RETRY_BUTTON_TEST_TAG: String = "app.skein.feature.chat.RetryButton"
public const val CHAT_MODE_CHIP_TEST_TAG: String = "app.skein.feature.chat.ModeChip"
public const val ACTIVE_PEER_NOTE_CHIP_TEST_TAG: String = "app.skein.feature.chat.ActivePeerNoteChip"

public const val SERVICE_DIED_BANNER_TEXT: String = "Couldn't finish the answer. The model had to restart."
public const val ENGINE_ERROR_BANNER_TEXT: String = "Couldn't finish the answer."
public const val CONTEXT_FULL_BANNER_TEXT: String =
    "The request is too large for this model. Shorten your message and send again."
public const val REQUEST_TOO_LARGE_BANNER_TEXT: String =
    "The request is too large to send. Shorten your message and send again."
public const val MODEL_CHANGED_BANNER_TEXT: String = "The model changed before the answer started. Try again."

/**
 * @param wikilinkSuggest backs the bottom bar's `[[` popup — typically
 *   `{ query -> vaultRepository.searchTitles(query).map { Suggestion(it.title) } }`.
 * @param onSlashCommand see [ChatBottomBar]'s doc — the command-palette seam.
 * @param onOpenSource a citation tap: opens the cited document.
 * @param topBar the NavDisplay shell entry's own bar; the context inspector is
 *   an entry of its own (skein-xtov.24.8).
 * @param presentation optional entry-owned projection. Its session entry store clears it on lock or pop;
 *   this screen must not dispose it when an adaptive scene merely stops presenting the entry.
 * @param initialMessage sent once, when this screen's state is first created:
 *   the landing's first message, handed over when its chat was just created.
 */
@Composable
public fun ChatScreen(
    docId: DocId,
    vaultRepository: VaultRepository,
    sendPipeline: SendPipeline,
    onOpenSource: (DocId) -> Unit,
    wikilinkSuggest: suspend (String) -> List<Suggestion>,
    modifier: Modifier = Modifier,
    importService: ImportService? = null,
    // UX-P0-14: the `[[` popup's `Create "x"` row must create the note it
    // names (it used to create nothing); an existing title is left alone.
    onCreateWikilink: suspend (String) -> Unit = { title ->
        if (vaultRepository.findByTitle(title) == null) {
            vaultRepository.createDocument(NewDocument(kind = DocumentKind.NOTE, title = title, bodyMd = ""))
        }
    },
    onSlashCommand: () -> Unit = {},
    topBar: @Composable () -> Unit = {},
    contextChip: @Composable () -> Unit = {},
    initialMessage: String? = null,
    turnController: ChatTurnController? = null,
    composerState: DraftComposerState? = null,
    tabletopHinge: DpRect? = null,
    modelStatus: ChatModelStatus = ChatModelStatus.Unavailable,
    selectedModelName: String? = null,
    availableModels: List<ChatModelChoice> = emptyList(),
    onSelectModel: ((String) -> Unit)? = null,
    onManageModels: (() -> Unit)? = null,
    findOpen: Boolean = false,
    onFindOpenChange: ((Boolean) -> Unit)? = null,
    threadSuggest: (suspend (String) -> List<ThreadRefSuggestion>)? = null,
    insertedText: Pair<Int, String>? = null,
    onEditAndFork: ((messageId: String) -> Unit)? = null,
    onBranchFromMessage: ((messageId: String) -> Unit)? = null,
    spaceId: PersonaId? = null,
    defaultSpaceId: PersonaId? = null,
    interactionMode: ChatInteractionMode = ChatInteractionMode.CHAT,
    onSelectMode: ((ChatInteractionMode) -> Unit)? = null,
    onBeforePlanApprove: (suspend () -> Unit)? = null,
    onApprovalResolved: (() -> Unit)? = null,
    activePeerNote: Pair<DocId, String>? = null,
    presentation: ChatViewModel? = null,
) {
    val scope = rememberCoroutineScope()
    val viewModel =
        presentation ?: remember(docId, vaultRepository, sendPipeline, onOpenSource, turnController) {
            ChatViewModel(
                chatDocId = docId,
                vaultRepository = vaultRepository,
                sendPipeline = sendPipeline,
                onOpenSource = onOpenSource,
                scope = scope,
                importService = importService,
                controller = turnController,
            )
        }

    DisposableEffect(viewModel, presentation) {
        onDispose { if (presentation == null) viewModel.dispose() }
    }

    LaunchedEffect(viewModel) { initialMessage?.let(viewModel::send) }

    val ownedTurn = remember(turnController, docId) { turnController?.state(docId) }
    // A global status change seeds ownership from the controller's current snapshot,
    // while collection keeps Stop/Done and FIFO handoffs reactive between engine updates.
    val modelTurn = key(modelStatus, turnController, docId) { ownedTurn?.collectAsState()?.value?.turn }
    val density = LocalDensity.current
    var paneHeight by remember { mutableIntStateOf(0) }
    var paneBounds by remember { mutableStateOf(Rect.Zero) }
    var localFindOpen by remember(docId) { mutableStateOf(false) }
    val isFindOpen = if (onFindOpenChange != null) findOpen else localFindOpen
    val setFindOpen: (Boolean) -> Unit = { open ->
        if (onFindOpenChange != null) onFindOpenChange(open) else localFindOpen = open
    }
    var findQuery by remember(docId) { mutableStateOf("") }
    val findMatches =
        remember(viewModel.messages, findQuery, isFindOpen) {
            if (isFindOpen) findChatMatches(viewModel.messages, findQuery) else emptyList()
        }
    var activeFindIndex by remember(docId) { mutableIntStateOf(0) }
    LaunchedEffect(findQuery, findMatches.size, isFindOpen) {
        activeFindIndex = if (findMatches.isEmpty()) 0 else findMatches.lastIndex
    }
    val activeFindMatch = findMatches.getOrNull(activeFindIndex)
    var localInsertSeq by remember(docId) { mutableIntStateOf(0) }
    var mergedInsert by remember(docId) { mutableStateOf<Pair<Int, String>?>(null) }
    LaunchedEffect(insertedText) {
        val ext = insertedText ?: return@LaunchedEffect
        localInsertSeq++
        mergedInsert = localInsertSeq to ext.second
    }
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .testTag(CHAT_SCREEN_TEST_TAG)
                .onPreviewKeyEvent { event ->
                    val findShortcut =
                        event.type == KeyEventType.KeyDown &&
                            event.key == Key.F &&
                            (event.isCtrlPressed || event.isMetaPressed)
                    if (findShortcut) {
                        setFindOpen(true)
                        true
                    } else {
                        false
                    }
                }.onSizeChanged { paneHeight = it.height }
                .onGloballyPositioned { paneBounds = it.boundsInWindow() },
    ) {
        val maxHeight = with(density) { paneHeight.toDp() }
        var headerHeight by remember { mutableIntStateOf(0) }
        var contextHeight by remember { mutableIntStateOf(0) }
        val composerMaxHeight =
            maxHeight * 0.6f - with(density) { (headerHeight + contextHeight).toDp() } - entryBottomObstruction()
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.onSizeChanged { headerHeight = it.height }) {
                topBar()
                if (isFindOpen) {
                    ChatFindBar(
                        query = findQuery,
                        onQueryChange = { findQuery = it },
                        matchCount = findMatches.size,
                        activeIndex = activeFindIndex,
                        onPrevious = {
                            if (findMatches.isNotEmpty()) {
                                activeFindIndex =
                                    if (activeFindIndex <= 0) findMatches.lastIndex else activeFindIndex - 1
                            }
                        },
                        onNext = {
                            if (findMatches.isNotEmpty()) {
                                activeFindIndex = (activeFindIndex + 1) % findMatches.size
                            }
                        },
                        onClose = {
                            findQuery = ""
                            setFindOpen(false)
                        },
                    )
                }
                if (viewModel.banner != ChatBanner.NONE) {
                    ChatErrorBanner(viewModel.banner, viewModel.canRetry, viewModel::retry)
                }
            }

            MessageList(
                messages = viewModel.messages,
                turnState = viewModel.turnState,
                streamingCitations = viewModel.streamingCitations,
                isExcerptExpanded = viewModel::isExcerptExpanded,
                onCitationTap = viewModel::onCitationTap,
                findQuery = if (isFindOpen) findQuery else "",
                activeFindMatch = activeFindMatch,
                latestActivitySteps = viewModel.latestActivitySteps,
                onEditAndFork = onEditAndFork,
                onBranchFromMessage = onBranchFromMessage,
                vaultRepository = vaultRepository,
                spaceId = spaceId,
                defaultSpaceId = defaultSpaceId,
                onOpenSource = onOpenSource,
                onQuickReply = viewModel::send,
                onApprovePlan = { prompt ->
                    scope.launch {
                        if (interactionMode == ChatInteractionMode.PLAN) {
                            if (onBeforePlanApprove != null) {
                                onBeforePlanApprove()
                            } else {
                                onSelectMode?.invoke(ChatInteractionMode.AGENT)
                            }
                        }
                        viewModel.send(prompt)
                    }
                },
                onApprovalResolved = onApprovalResolved,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )

            HingeSafeChatControls(
                contentTopInWindow = with(density) { (paneBounds.top + headerHeight).toDp() },
                bottomInWindow = with(density) { paneBounds.bottom.toDp() },
                hinge = tabletopHinge,
            ) {
                Column(Modifier.onSizeChanged { contextHeight = it.height }) {
                    DraftLoadNotice(composerState)
                    activePeerNote?.let { (_, noteTitle) ->
                        ActivePeerNoteBar(
                            noteTitle = noteTitle,
                            onReference = {
                                localInsertSeq++
                                mergedInsert = localInsertSeq to "[[$noteTitle]]"
                            },
                        )
                    }
                }
                ChatBottomBar(
                    isGenerating = viewModel.isGenerating,
                    onSend = { text ->
                        if (composerState == null) {
                            viewModel.send(text)
                        } else {
                            composerState.snapshot?.let { viewModel.enqueueControlled(it.draft.text, it.version) }
                        }
                    },
                    composerState = composerState,
                    maxHeight = composerMaxHeight,
                    onCancel = viewModel::cancel,
                    wikilinkSuggest = wikilinkSuggest,
                    onAttach = viewModel::attach,
                    onCreateWikilink = onCreateWikilink,
                    onSlashCommand = onSlashCommand,
                    onQueueFollowUp = viewModel::queueFollowUp,
                    queuedFollowUps = viewModel.queuedFollowUps,
                    onCancelQueuedFollowUp = viewModel::cancelQueuedFollowUp,
                    onSendQueuedFollowUp = viewModel::sendQueuedFollowUpNow,
                    threadSuggest = threadSuggest,
                    insertedText = mergedInsert,
                    modifier = Modifier.fillMaxWidth(),
                    controls = {
                        contextChip()
                        if (onSelectMode != null) {
                            ChatModeChip(
                                mode = interactionMode,
                                onSelectMode = onSelectMode,
                            )
                        }
                        ChatModelIndicator(
                            modelStatus,
                            Modifier.weight(1f, fill = false),
                            ownedTurn = modelTurn,
                            compact = true,
                            selectedModelName = selectedModelName,
                            availableModels = availableModels,
                            onSelectModel = onSelectModel,
                            onManageModels = onManageModels,
                        )
                    },
                )
            }
        }
    }
}

/** Fixed product copy only; transport diagnostics and user content never become error text. */
@Composable
internal fun ChatErrorBanner(
    banner: ChatBanner,
    canRetry: Boolean,
    onRetry: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth().testTag(ERROR_BANNER_TEST_TAG),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text =
                    when (banner) {
                        ChatBanner.SERVICE_DIED -> SERVICE_DIED_BANNER_TEXT
                        ChatBanner.CONTEXT_FULL -> CONTEXT_FULL_BANNER_TEXT
                        ChatBanner.REQUEST_TOO_LARGE -> REQUEST_TOO_LARGE_BANNER_TEXT
                        ChatBanner.MODEL_CHANGED -> MODEL_CHANGED_BANNER_TEXT
                        ChatBanner.NO_ANSWER_SAVED -> "No answer was saved."
                        else -> ENGINE_ERROR_BANNER_TEXT
                    },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            if (canRetry) {
                SkeinButton(
                    onClick = onRetry,
                    modifier = Modifier.align(Alignment.End).testTag(RETRY_BUTTON_TEST_TAG),
                ) { Text("Try again") }
            }
        }
    }
}

@Composable
internal fun DraftLoadNotice(composer: DraftComposerState?) {
    if (composer?.status is DraftLoadState.LoadError) {
        SkeinNotice(
            title = "Draft couldn't be loaded",
            body = "Try loading it again before writing a message.",
            action = SkeinAction("Try again", onClick = composer::retryLoad),
        )
    }
}

@Composable
private fun ChatModeChip(
    mode: ChatInteractionMode,
    onSelectMode: (ChatInteractionMode) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val anchor = rememberSkeinMenuAnchor()
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    val active = mode != ChatInteractionMode.CHAT

    Box(Modifier.padding(end = SkeinSpacing.space4).skeinMenuAnchor(anchor)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space4),
            modifier =
                Modifier
                    .clip(shape)
                    .background(if (active) colors.secondaryContainer else colors.surfaceContainerLow)
                    .border(SkeinSize.hairline, colors.outlineVariant, shape)
                    .clickable { expanded = true }
                    .testTag(CHAT_MODE_CHIP_TEST_TAG)
                    .padding(horizontal = SkeinSpacing.space8, vertical = 6.dp),
        ) {
            Text(
                text = mode.label,
                style = MaterialTheme.typography.labelMedium,
                color = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                maxLines = 1,
            )
        }
        SkeinDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            anchorBounds = anchor.boundsInWindow,
        ) {
            ChatInteractionMode.entries.forEach { option ->
                val desc =
                    when (option) {
                        ChatInteractionMode.CHAT -> "Direct conversation"
                        ChatInteractionMode.PLAN -> "Plan steps & clarifying questions first"
                        ChatInteractionMode.AGENT -> "Multi-step read-only vault search & edit diffs"
                    }
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(option.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                desc,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    },
                    trailingIcon =
                        if (option == mode) {
                            { Icon(painterResource(SkeinIcons.Check), contentDescription = null) }
                        } else {
                            null
                        },
                    onClick = {
                        expanded = false
                        onSelectMode(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun ActivePeerNoteBar(
    noteTitle: String,
    onReference: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space4)
                .clip(shape)
                .background(colors.surfaceContainerLow)
                .border(SkeinSize.hairline, colors.outlineVariant, shape)
                .clickable(onClick = onReference)
                .testTag(ACTIVE_PEER_NOTE_CHIP_TEST_TAG)
                .padding(horizontal = SkeinSpacing.space12, vertical = 6.dp),
    ) {
        Icon(
            painter = painterResource(SkeinIcons.Note),
            contentDescription = null,
            tint = colors.primary,
            modifier = Modifier.size(SkeinSize.iconChip),
        )
        Text(
            text = "Viewing: [[$noteTitle]]",
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "Reference",
            style = MaterialTheme.typography.labelSmall,
            color = colors.primary,
        )
    }
}
