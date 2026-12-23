// skein-xtov.24.8 (AL-09a): the Chat destination's NavDisplay entries
// (ADAPTIVE_LAYOUT_SPEC.md §8.2, §4.2; CHAT_UX_SPEC.md §3, §12, §17): the
// Chat root (the landing in a drawer window, the Conversations list with a
// rail), the NewChatKey landing, the conversation, the context inspector and
// an opened source. Every entry reads ids from its key and shows titles only
// on screen: never in a key, a log line or the saved state (SECURITY_REVIEW_D7.md M1, M13).
package app.skein.feature.chat.entries

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.viewmodel.compose.viewModel
import app.skein.core.designsystem.components.SkeinAction
import app.skein.core.designsystem.components.SkeinContextChip
import app.skein.core.designsystem.components.SkeinNotice
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.ChatDraftKey
import app.skein.core.model.DocId
import app.skein.core.model.DocumentKind
import app.skein.core.model.ImportService
import app.skein.core.model.Persona
import app.skein.core.model.TimelineFilter
import app.skein.core.model.VaultRepository
import app.skein.core.navigation.ChatContextKey
import app.skein.core.navigation.ChatHomeKey
import app.skein.core.navigation.ChatKey
import app.skein.core.navigation.ChatSourceKey
import app.skein.core.navigation.Destination
import app.skein.core.navigation.NavMode
import app.skein.core.navigation.NewChatKey
import app.skein.core.navigation.SkeinId
import app.skein.core.navigation.SkeinKey
import app.skein.core.navigation.TransientKey
import app.skein.core.navigation.TransientKind
import app.skein.core.navigation.contentKey
import app.skein.feature.chat.ChatBranching
import app.skein.feature.chat.ChatInteractionMode
import app.skein.feature.chat.ChatKnowledge
import app.skein.feature.chat.ChatModelChoice
import app.skein.feature.chat.ChatModelStatus
import app.skein.feature.chat.ChatRightPanel
import app.skein.feature.chat.ChatScreen
import app.skein.feature.chat.ChatThreadMetadata
import app.skein.feature.chat.ChatTurnController
import app.skein.feature.chat.ChatTurnState
import app.skein.feature.chat.SendPipeline
import app.skein.feature.chat.SideChatDialog
import app.skein.feature.chat.TemporaryChatController
import app.skein.feature.chat.ThreadRefSuggestion
import app.skein.feature.chat.belongsToSpace
import app.skein.feature.chat.drafts.SessionDraftStore
import app.skein.feature.chat.drafts.rememberDraftComposerState
import app.skein.feature.editor.autocomplete.Suggestion
import app.skein.feature.editor.entries.KnowledgeEntryDeps
import app.skein.feature.editor.entries.SourceEntry
import app.skein.feature.shell.container.ChatHistoryItem
import app.skein.feature.shell.host.EntryAction
import app.skein.feature.shell.host.EntryDocument
import app.skein.feature.shell.host.EntryTopBar
import app.skein.feature.shell.host.GoneEntry
import app.skein.feature.shell.host.LocalSheetMode
import app.skein.feature.shell.host.LocalSkeinWindowLayout
import app.skein.feature.shell.host.SheetMode
import app.skein.feature.shell.host.SheetPeekRow
import app.skein.feature.shell.host.SkeinShellState
import app.skein.feature.shell.host.followById
import app.skein.feature.shell.host.navMode
import app.skein.feature.shell.host.open
import app.skein.feature.shell.host.rememberEntryDocument
import app.skein.feature.shell.layout.SkeinNavContainer
import app.skein.feature.shell.layout.SkeinPosture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * What the Chat entries need from the open vault. [sendPipeline] is null only
 * where a session has no model services (test fixtures); [hasModel] is false
 * until a default model exists. [history] is the same list the drawer shows.
 * [knowledge]'s clock and zone date the rows.
 */
class ChatEntryDeps(
    val repository: VaultRepository,
    val knowledge: KnowledgeEntryDeps,
    val sendPipeline: SendPipeline?,
    val hasModel: Boolean,
    val handoff: ChatHandoff,
    val importService: ImportService? = null,
    val history: List<ChatHistoryItem> = emptyList(),
    val turns: ChatTurnController? = null,
    val drafts: SessionDraftStore? = null,
    val defaultSpaceId: String? = null,
    val modelStatus: ChatModelStatus = ChatModelStatus.Unavailable,
    val availableModels: List<ChatModelChoice> = emptyList(),
    val onSelectDefaultModel: ((String) -> Unit)? = null,
    val onManageModels: (() -> Unit)? = null,
    /** Requests the shared confirmation dialog; never deletes directly. Null hides Delete. */
    val onDelete: ((DocId) -> Unit)? = null,
    /** Requests the chat rename dialog. Null hides Rename. */
    val onRenameChat: ((DocId) -> Unit)? = null,
    /** Requests the chat snooze dialog. Null hides Snooze. */
    val onSnoozeChat: ((DocId) -> Unit)? = null,
    /** Session-owned zero-persistence temporary chat controller (skein-4v3c). Null hides entry points. */
    val tempChat: TemporaryChatController? = null,
    /** Open note in the peer split pane when split view is active (title kept in memory only). */
    val activePeerNote: Pair<DocId, String>? = null,
    /** Opens a note beside the active chat on unfolded/large screens. */
    val onOpenNoteBeside: ((DocId) -> Unit)? = null,
    /** Opens the Branch Tree dialog anchored on a chat. */
    val onShowBranches: ((DocId) -> Unit)? = null,
    /** Runs non-destructive `/compact` on a chat. */
    val onCompactChat: ((DocId) -> Unit)? = null,
    /** Enables the composer's Chat / Plan / Agent mode picker when wired by the app shell. */
    val enableInteractionModes: Boolean = false,
)

/**
 * The landing's first message, from its send to the new chat's screen, which
 * sends it (CHAT_UX_SPEC.md §11.4). Memory only, for this session: the caller
 * holds it under the vault gate, so a lock drops it (SECURITY_REVIEW_D7.md M6).
 */
class ChatHandoff {
    private val pending = ConcurrentHashMap<String, String>()
    private val pendingDrafts = ConcurrentHashMap<String, String>()
    private val _draftSignal = MutableStateFlow(0)

    /** Incremented each time [putDraft] is called so already-open routes react immediately. */
    val draftSignal: StateFlow<Int> = _draftSignal.asStateFlow()

    internal fun put(
        chatId: String,
        text: String,
    ) {
        pending[chatId] = text
    }

    internal fun take(chatId: String): String? = pending.remove(chatId)

    /** Pre-fills the composer without sending (used by Edit & fork and local `/` skills). */
    fun putDraft(
        targetId: String,
        text: String,
    ) {
        pendingDrafts[targetId] = text
        _draftSignal.value = _draftSignal.value + 1
    }

    internal fun takeDraft(targetId: String): String? = pendingDrafts.remove(targetId)
}

object ChatEntryTestTags {
    const val CONVERSATIONS = "chat_entry_conversations"
    const val LANDING = "chat_entry_landing"
    const val INSPECTOR = "chat_entry_inspector"
    const val INSPECTOR_PEEK = "chat_entry_inspector_peek"
    const val CONTEXT_ACTION = "chat_entry_context_action"
    const val NEW_CHAT_ACTION = "chat_entry_new_chat_action"
    const val UNAVAILABLE = "chat_entry_unavailable"
    const val DELETE_MENU = "chat_entry_delete_menu"
}

/** One Chat key's content (§8.2). The Chat root renders by container: the landing in a drawer, else Conversations. */
@Composable
fun ChatEntry(
    key: SkeinKey,
    shell: SkeinShellState,
    deps: ChatEntryDeps,
) {
    when (key) {
        ChatHomeKey ->
            if (LocalSkeinWindowLayout.current.nav == SkeinNavContainer.DRAWER) {
                NewChatLanding(key, shell, deps)
            } else {
                val spaces by deps.knowledge.personas.collectAsState(emptyList())
                ConversationsPane(
                    shell,
                    deps.history,
                    deps.knowledge.clock(),
                    deps.knowledge.zone,
                    groupBySpace = spaces.size > 1,
                )
            }
        is NewChatKey -> NewChatLanding(key, shell, deps)
        is ChatKey -> ChatRoute(key, key.chatId.value, key.chatId, shell, deps)
        is ChatContextKey -> ChatInspector(key, shell, deps)
        is ChatSourceKey -> SourceEntry(key, key.docId.value, shell, deps.knowledge)
        is TransientKey -> {
            if (key.kind == TransientKind.TEMP_CHAT) {
                TemporaryChatRoute(key, shell, deps)
                return
            }
            val raw = shell.nav.rawIdOf(key) ?: return
            when (key.kind) {
                TransientKind.CHAT -> ChatRoute(key, raw, null, shell, deps)
                TransientKind.SOURCE -> SourceEntry(key, raw, shell, deps.knowledge)
                else -> Unit
            }
        }
        else -> Unit
    }
}

/** The Conversations pane's empty detail (§4.1): the landing, so `[Chat]` and `[Chat, New chat]` look the same. */
@Composable
fun ChatDetailPlaceholder(
    shell: SkeinShellState,
    deps: ChatEntryDeps,
) = NewChatLanding(null, shell, deps)

@Composable
private fun ChatRoute(
    key: SkeinKey,
    rawId: String,
    chatId: SkeinId?,
    shell: SkeinShellState,
    deps: ChatEntryDeps,
) {
    val document = rememberEntryDocument(deps.repository, rawId)
    if (document is EntryDocument.Gone) {
        shell.GoneEntry(rawId, "This chat was deleted.", Destination.CHAT, "Go to Chats")
        return
    }
    val pipeline = deps.sendPipeline
    if (document !is EntryDocument.Present || pipeline == null) {
        if (pipeline == null) {
            Text(
                "Chat is unavailable in this build.",
                Modifier.padding(SkeinSpacing.space16).testTag(ChatEntryTestTags.UNAVAILABLE),
            )
        }
        return
    }
    val scope = rememberCoroutineScope()
    val repository = deps.repository
    // A citation or an inspector passage (§8.3 rule 2): the source opens beside the chat, or over it on one pane.
    val sources: (DocId) -> Unit =
        remember(rawId) {
            { docId ->
                if (chatId != null) {
                    shell.navigate { openSource(it, chatId, docId) }
                } else {
                    scope.launch { shell.followById(repository, docId) }
                }
            }
        }
    val presentation =
        viewModel(key = "chat.presentation") {
            ChatEntryPresentation(
                rawId,
                repository,
                pipeline,
                deps.importService,
                deps.turns,
                if (deps.turns == null) deps.handoff.take(rawId) else null,
            )
        }
    SideEffect { presentation.openSource = sources }
    val composer = deps.drafts?.let { rememberDraftComposerState(it, ChatDraftKey.Existing(rawId)) }
    val onePane = LocalSkeinWindowLayout.current.maxPanes == 1
    val phone = LocalSkeinWindowLayout.current.navMode() == NavMode.PHONE
    val isStoredChat = document.document.kind == DocumentKind.CHAT
    val deleteRequest = deps.onDelete?.takeIf { isStoredChat }
    val deleteDisabledReason = if (deleteRequest != null) rememberChatDeleteDisabledReason(deps.turns, rawId) else null
    val isPinned = isStoredChat && ChatThreadMetadata.isPinned(document.document)
    val isArchived = isStoredChat && ChatThreadMetadata.isArchived(document.document)
    val isSnoozed = isStoredChat && ChatThreadMetadata.isSnoozed(document.document, deps.knowledge.clock())
    val interactionMode =
        if (isStoredChat) ChatThreadMetadata.interactionMode(document.document) else ChatInteractionMode.CHAT
    val chatModelId = if (isStoredChat) ChatThreadMetadata.modelId(document.document) else null
    val chatModels =
        remember(deps.availableModels, chatModelId) {
            if (chatModelId == null) {
                deps.availableModels
            } else {
                val hasOverride = deps.availableModels.any { it.id == chatModelId }
                if (hasOverride) {
                    deps.availableModels.map { it.copy(isSelected = it.id == chatModelId) }
                } else {
                    deps.availableModels
                }
            }
        }
    val selectedModelName = chatModels.firstOrNull { it.isSelected }?.displayName
    var findOpen by remember(rawId) { mutableStateOf(false) }
    var lastFindRequest by remember(rawId) { mutableIntStateOf(shell.chatFindRequest) }
    LaunchedEffect(shell.chatFindRequest) {
        if (shell.chatFindRequest != lastFindRequest) {
            lastFindRequest = shell.chatFindRequest
            findOpen = true
        }
    }
    var activeSideChatId by remember(rawId) { mutableStateOf<DocId?>(null) }
    var openingSideChat by remember(rawId) { mutableStateOf(false) }
    var lastSideRequest by remember(rawId) { mutableIntStateOf(shell.sideChatRequest) }
    val openSideChat: () -> Unit = {
        if (isStoredChat && activeSideChatId == null && !openingSideChat) {
            openingSideChat = true
            scope.launch {
                try {
                    val side = ChatBranching.createSideChat(repository, rawId)
                    activeSideChatId = side.id
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Leave closed if vault is locking or chat was deleted.
                } finally {
                    openingSideChat = false
                }
            }
        }
    }
    LaunchedEffect(shell.sideChatRequest) {
        if (shell.sideChatRequest != lastSideRequest) {
            lastSideRequest = shell.sideChatRequest
            openSideChat()
        }
    }
    var insertSeq by remember(rawId) { mutableIntStateOf(0) }
    var insertedText by remember(rawId) { mutableStateOf<Pair<Int, String>?>(null) }
    val draftSignal by deps.handoff.draftSignal.collectAsState()
    LaunchedEffect(rawId, draftSignal) {
        deps.handoff.takeDraft(rawId)?.let { prefill ->
            insertSeq++
            insertedText = insertSeq to prefill
        }
    }
    val chatSpaceId = document.document.personaId
    val threadSuggest: suspend (String) -> List<ThreadRefSuggestion> =
        remember(repository, rawId, chatSpaceId) {
            { query ->
                val needle = query.trim().lowercase()
                val chats =
                    repository
                        .observeTimeline(
                            TimelineFilter(personaId = chatSpaceId, kinds = setOf(DocumentKind.CHAT)),
                            limit = 60,
                        ).first()
                chats
                    .filter {
                        it.id != rawId &&
                            it.personaId == chatSpaceId &&
                            !ChatThreadMetadata.isArchived(it)
                    }.filter { needle.isEmpty() || it.title.lowercase().contains(needle) }
                    .take(8)
                    .map {
                        ThreadRefSuggestion(
                            id = it.id,
                            title = it.title.ifBlank { UNTITLED_CHAT },
                            isSideChat = ChatThreadMetadata.parentChatId(it) != null,
                        )
                    }
            }
        }
    ChatScreen(
        docId = rawId,
        vaultRepository = repository,
        sendPipeline = pipeline,
        onOpenSource = sources,
        wikilinkSuggest = { query -> repository.searchTitles(query).map { Suggestion(it.title) } },
        importService = deps.importService,
        onSlashCommand = { shell.openSearch("/") },
        presentation = presentation.model,
        turnController = deps.turns,
        composerState = composer,
        modelStatus = deps.modelStatus,
        selectedModelName = selectedModelName,
        availableModels = chatModels,
        onSelectModel =
            if (isStoredChat && deps.availableModels.isNotEmpty()) {
                { modelId ->
                    scope.launch {
                        runCatching { ChatThreadMetadata.setModelId(repository, rawId, modelId) }
                    }
                }
            } else {
                null
            },
        onManageModels = deps.onManageModels,
        findOpen = findOpen,
        onFindOpenChange = { findOpen = it },
        threadSuggest = if (isStoredChat) threadSuggest else null,
        insertedText = insertedText,
        onEditAndFork =
            if (isStoredChat) {
                { messageId ->
                    scope.launch {
                        runCatching { ChatBranching.forkBeforeForEdit(repository, rawId, messageId) }
                            .getOrNull()
                            ?.let { (forked, originalText) ->
                                deps.handoff.putDraft(forked.id, originalText)
                                shell.open(forked)
                            }
                    }
                }
            } else {
                null
            },
        onBranchFromMessage =
            if (isStoredChat) {
                { messageId ->
                    scope.launch {
                        runCatching { ChatBranching.forkUpTo(repository, rawId, messageId) }
                            .getOrNull()
                            ?.let { forked -> shell.open(forked) }
                    }
                }
            } else {
                null
            },
        spaceId = document.document.personaId,
        defaultSpaceId = deps.defaultSpaceId,
        interactionMode = interactionMode,
        onSelectMode =
            if (isStoredChat && (deps.enableInteractionModes || interactionMode != ChatInteractionMode.CHAT)) {
                { mode ->
                    scope.launch {
                        runCatching { ChatThreadMetadata.setInteractionMode(repository, rawId, mode) }
                    }
                }
            } else {
                null
            },
        onBeforePlanApprove =
            if (isStoredChat) {
                {
                    runCatching {
                        ChatThreadMetadata.setInteractionMode(repository, rawId, ChatInteractionMode.AGENT)
                    }
                }
            } else {
                null
            },
        onApprovalResolved =
            if (isStoredChat) {
                {
                    scope.launch {
                        runCatching { ChatThreadMetadata.setNeedsApproval(repository, rawId, false) }
                    }
                }
            } else {
                null
            },
        activePeerNote = deps.activePeerNote.takeIf { !onePane },
        tabletopHinge = (LocalSkeinWindowLayout.current.posture as? SkeinPosture.Tabletop)?.hinge,
        contextChip = {
            if (chatId != null) {
                val label = if (ChatKnowledge.enabled(document.document)) "Knowledge on" else "Knowledge off"
                SkeinContextChip(
                    label = label,
                    contentDescription = "Context: $label. Inspect context.",
                    modifier =
                        Modifier.padding(end = SkeinSpacing.space4).testTag(ChatEntryTestTags.CONTEXT_ACTION),
                    onClick = {
                        val inspector = ChatContextKey(chatId)
                        shell.navigate { follow(it, inspector) }
                        if (onePane) shell.sheets.expand(inspector.contentKey)
                    },
                )
            }
        },
        topBar = {
            Column {
                // Like a thread beside its project: the chat's Space, shown once there is more than one.
                val spaces by deps.knowledge.personas.collectAsState(emptyList())
                val spaceName =
                    spaces
                        .takeIf { it.size > 1 }
                        ?.firstOrNull { it.id == document.document.personaId }
                        ?.name
                shell.EntryTopBar(
                    key,
                    document.document.title.ifBlank { UNTITLED_CHAT },
                    subtitle = spaceName,
                ) {
                    if (phone) {
                        EntryAction(
                            SkeinIcons.NewChat,
                            "New chat",
                            Modifier.testTag(ChatEntryTestTags.NEW_CHAT_ACTION),
                        ) {
                            shell.navigate { goTo(it, NewChatKey(SkeinId.random())) }
                        }
                    }
                    if (deleteRequest != null) {
                        ChatDeleteMenu(
                            disabledReason = deleteDisabledReason,
                            onDelete = { requestChatDelete(rawId, deps.turns, deleteRequest) },
                            isPinned = isPinned,
                            isArchived = isArchived,
                            isSnoozed = isSnoozed,
                            onSideChat = openSideChat,
                            onFindInChat = { findOpen = true },
                            onForkChat = {
                                scope.launch {
                                    runCatching { ChatBranching.forkUpTo(repository, rawId, null) }
                                        .getOrNull()
                                        ?.let { forked -> shell.open(forked) }
                                }
                            },
                            onShowBranches = deps.onShowBranches?.let { fn -> { fn(rawId) } },
                            onCompactChat = deps.onCompactChat?.let { fn -> { fn(rawId) } },
                            onRename = deps.onRenameChat?.let { fn -> { fn(rawId) } },
                            onSnooze = deps.onSnoozeChat?.let { fn -> { fn(rawId) } },
                            onTogglePin = {
                                scope.launch {
                                    runCatching { ChatThreadMetadata.setPinned(repository, rawId, !isPinned) }
                                }
                            },
                            onToggleArchive = {
                                scope.launch {
                                    runCatching { ChatThreadMetadata.setArchived(repository, rawId, !isArchived) }
                                }
                            },
                        )
                    }
                }
                if (!deps.hasModel) NoModelNotice(shell)
            }
        },
    )
    activeSideChatId?.let { sideId ->
        SideChatDialog(
            sideChatId = sideId,
            vaultRepository = repository,
            sendPipeline = pipeline,
            onOpenSource = sources,
            onAddToParent = { summary ->
                insertSeq++
                insertedText = insertSeq to summary
            },
            onDismiss = { activeSideChatId = null },
            turnController = deps.turns,
            modelStatus = deps.modelStatus,
            cleanupScope = scope,
            selectedModelName = selectedModelName,
            availableModels = chatModels,
            onManageModels = deps.onManageModels,
            spaceId = chatSpaceId,
        )
    }
}

/** CHAT_UX_SPEC.md §11.3: the no-model card; the one next action is Models (AL-09b's destination). */
@Composable
internal fun NoModelNotice(shell: SkeinShellState) {
    SkeinNotice(
        title = "Add a model to start",
        body = "Skein runs AI models on this device. Nothing leaves it.",
        action = SkeinAction("Choose a model") { shell.navigate { switchTo(it, Destination.MODELS) } },
        modifier = Modifier.padding(SkeinSpacing.space16),
    )
}

/**
 * The context inspector (CHAT_UX_SPEC.md §17): what the chat's last answer used.
 * On one pane after a fold it is the one-line peek (§4.2 "collapsed into the chip row").
 * ponytail: only the Knowledge section, from the pipeline's last turn when it
 * was this chat's; the per-turn record and the other sections are C1 and Wave 7.
 */
@Composable
private fun ChatInspector(
    key: ChatContextKey,
    shell: SkeinShellState,
    deps: ChatEntryDeps,
) {
    val document = rememberEntryDocument(deps.repository, key.chatId.value)
    if (document is EntryDocument.Gone) {
        shell.GoneEntry(key.chatId.value, "This chat was deleted.", Destination.CHAT, "Go to Chats")
        return
    }
    if (document !is EntryDocument.Present) return
    val lastOutcome =
        deps.sendPipeline
            ?.lastOutcome
            ?.collectAsState()
            ?.value
    val turn =
        deps.turns
            ?.state(key.chatId.value)
            ?.collectAsState()
            ?.value
    val outcome = turn?.outcome ?: lastOutcome?.takeIf { deps.turns == null && it.chatDocId == key.chatId.value }
    // Only passages that survived the prompt budget were supplied to the model.
    val items =
        outcome
            ?.assembled
            ?.citations
            ?.values
            ?.toList()
            .orEmpty()
    val sourceCount = items.distinctBy { it.docId }.size
    val knowledgeEnabled = ChatKnowledge.enabled(document.document)
    val inspectorScroll = rememberScrollState()
    if (LocalSheetMode.current == SheetMode.PEEK) {
        val knowledgeLabel = if (knowledgeEnabled) "Knowledge on" else "Knowledge off"
        val summary = if (outcome == null) knowledgeLabel else "$knowledgeLabel · ${sourcesLabel(sourceCount)}"
        SheetPeekRow(
            summary,
            Modifier.testTag(ChatEntryTestTags.INSPECTOR_PEEK),
        )
        return
    }
    val scope = rememberCoroutineScope()
    var saving by remember(key.chatId) { mutableStateOf(false) }
    var saveFailed by remember(key.chatId) { mutableStateOf(false) }
    val sources: (DocId) -> Unit =
        remember(key.chatId) { { docId -> shell.navigate { openSource(it, key.chatId, docId) } } }
    val spaceNotes by remember(deps.repository, document.document.personaId, deps.defaultSpaceId) {
        val chatSpace = document.document.personaId
        val filterId =
            if (deps.defaultSpaceId != null && (chatSpace == deps.defaultSpaceId || chatSpace == null)) {
                null
            } else {
                chatSpace
            }
        deps.repository.observeTimeline(
            TimelineFilter(personaId = filterId, kinds = setOf(DocumentKind.NOTE)),
            limit = 160,
        )
    }.collectAsState(emptyList())
    val scopedSpaceNotes =
        remember(spaceNotes, document.document.personaId, deps.defaultSpaceId) {
            spaceNotes
                .filter { belongsToSpace(it.personaId, document.document.personaId, deps.defaultSpaceId) }
                .take(40)
        }
    val canSplitPanes = LocalSkeinWindowLayout.current.maxPanes >= 2
    val showContextGauge = deps.onCompactChat != null
    val contextTokensUsed =
        if (showContextGauge) {
            outcome?.assembled?.formattedTokens ?: outcome?.assembled?.estimatedTokens
        } else {
            null
        }
    val contextLength = if (showContextGauge) outcome?.assembled?.contextLength else null
    Column(Modifier.fillMaxSize().testTag(ChatEntryTestTags.INSPECTOR)) {
        shell.EntryTopBar(key, "Context")
        ChatRightPanel(
            items = items,
            activitySteps = outcome?.activitySteps.orEmpty(),
            spaceNotes = scopedSpaceNotes,
            onOpenSource = sources,
            knowledgeEnabled = knowledgeEnabled,
            hasTurn = outcome != null,
            scrollState = inspectorScroll,
            knowledgeChangePending = saving,
            knowledgeChangeFailed = saveFailed,
            contextTokensUsed = contextTokensUsed,
            contextLength = contextLength,
            onCompactChat = deps.onCompactChat?.let { fn -> { fn(key.chatId.value) } },
            onOpenBeside = deps.onOpenNoteBeside.takeIf { canSplitPanes },
            onKnowledgeChange = { enabled ->
                if (!saving) {
                    saving = true
                    saveFailed = false
                    scope.launch {
                        try {
                            ChatKnowledge.setEnabled(deps.repository, key.chatId.value, enabled)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            saveFailed = true
                        } finally {
                            saving = false
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
    }
}

private fun sourcesLabel(count: Int) = if (count == 1) "1 source" else "$count sources"

/**
 * The chat history (CHAT_UX_SPEC.md §12) for the drawer and the Conversations
 * pane: every chat, newest activity first, the open one selected. A row opens
 * its chat (go to). ponytail: no preview line or answering ring until the
 * chat-summary projection (ask B7). Rename stays hidden until its dialog;
 * Delete is supplied by the shared confirmation requester (LC-22).
 */
@Composable
fun rememberChatHistory(
    repository: VaultRepository,
    shell: SkeinShellState,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = LocalLocale.current.platformLocale,
    now: () -> Long = System::currentTimeMillis,
    onDelete: ((DocId) -> Unit)? = null,
    onRename: ((DocId) -> Unit)? = null,
    onSnooze: ((DocId) -> Unit)? = null,
    onShowBranches: ((DocId) -> Unit)? = null,
    turns: ChatTurnController? = null,
    spaces: List<Persona> = emptyList(),
): List<ChatHistoryItem> {
    val chats by remember(repository) {
        repository.observeTimeline(TimelineFilter(kinds = setOf(DocumentKind.CHAT)), limit = HISTORY_LIMIT)
    }.collectAsState(emptyList())
    val scope = rememberCoroutineScope()
    val spaceNames = remember(spaces) { spaces.associate { it.id to it.name } }
    val open =
        shell.nav
            .stack(Destination.CHAT)
            .lastOrNull { key ->
                key is ChatKey || (key is TransientKey && key.kind == TransientKind.CHAT)
            }?.let { key ->
                when (key) {
                    is ChatKey -> key.chatId.value
                    is TransientKey -> shell.nav.rawIdOf(key)
                    else -> null
                }
            }
    var wakeTick by remember { mutableIntStateOf(0) }
    val nowMillis = remember(wakeTick, chats) { now() }
    val nextSnoozeExpiry =
        chats
            .mapNotNull { ChatThreadMetadata.snoozedUntilMillis(it) }
            .filter { it > nowMillis }
            .minOrNull()
    LaunchedEffect(nextSnoozeExpiry) {
        val target = nextSnoozeExpiry ?: return@LaunchedEffect
        val waitMs = (target - now()).coerceAtLeast(1_000L).coerceAtMost(3_600_000L)
        kotlinx.coroutines.delay(waitMs)
        wakeTick++
    }
    val branchCounts =
        remember(chats) {
            buildMap<DocId, Int> {
                for (c in chats) {
                    val parent = ChatThreadMetadata.forkedFromChatId(c) ?: ChatThreadMetadata.parentChatId(c)
                    if (parent != null) put(parent, (get(parent) ?: 0) + 1)
                }
            }
        }
    return chats
        .filter { ChatThreadMetadata.parentChatId(it) == null }
        .map { chat ->
            key(chat.id) {
                val turnSnapshot = remember(turns, chat.id) { turns?.state(chat.id) }?.collectAsState()?.value
                val isAnswering =
                    turnSnapshot?.turn.let {
                        it is ChatTurnState.Queued || it is ChatTurnState.Thinking || it is ChatTurnState.Streaming
                    }
                val disabledReason = if (onDelete != null) rememberChatDeleteDisabledReason(turns, chat.id) else null
                val pinned = ChatThreadMetadata.isPinned(chat)
                val archived = ChatThreadMetadata.isArchived(chat)
                val snoozed = ChatThreadMetadata.isSnoozed(chat, nowMillis)
                val needsApproval = ChatThreadMetadata.needsApproval(chat)
                val isBranch = ChatThreadMetadata.forkedFromChatId(chat) != null
                val branchCount = branchCounts[chat.id] ?: 0
                ChatHistoryItem(
                    id = chat.id,
                    title = chat.title.ifBlank { UNTITLED_CHAT },
                    lastMessageAtMillis = chat.updatedAt,
                    timeLabel = chatTimeLabel(chat.updatedAt, nowMillis, zone, locale),
                    isAnswering = isAnswering,
                    needsApproval = needsApproval,
                    isBranch = isBranch,
                    branchCount = branchCount,
                    isSelected = chat.id == open,
                    spaceId = chat.personaId,
                    spaceName = chat.personaId?.let(spaceNames::get),
                    isPinned = pinned,
                    isArchived = archived,
                    isSnoozed = snoozed,
                    onOpen = { shell.open(chat) },
                    onShowBranches = onShowBranches?.let { request -> { request(chat.id) } },
                    onTogglePin = {
                        scope.launch { runCatching { ChatThreadMetadata.setPinned(repository, chat.id, !pinned) } }
                    },
                    onSnooze = onSnooze?.let { request -> { request(chat.id) } },
                    onToggleArchive = {
                        scope.launch { runCatching { ChatThreadMetadata.setArchived(repository, chat.id, !archived) } }
                    },
                    onRename = onRename?.let { request -> { request(chat.id) } },
                    onDelete = onDelete?.let { request -> { requestChatDelete(chat.id, turns, request) } },
                    deleteDisabledReason = disabledReason,
                )
            }
        }
}

/** §12.3: Today and Yesterday → "9:41"; the previous 7 days → "Tue"; older → "3 Sep". */
internal fun chatTimeLabel(
    millis: Long,
    nowMillis: Long,
    zone: ZoneId,
    locale: Locale,
): String {
    val at = Instant.ofEpochMilli(millis).atZone(zone)
    val age = ChronoUnit.DAYS.between(at.toLocalDate(), Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate())
    val format =
        when {
            age <= 1 -> DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
            age <= 7 -> DateTimeFormatter.ofPattern("EEE")
            else -> DateTimeFormatter.ofPattern("d MMM")
        }
    return at.format(format.withLocale(locale))
}

internal const val UNTITLED_CHAT = "Untitled chat"

/** The drawer and pane show the most recent chats; older ones wait for chat search (§12.4). */
private const val HISTORY_LIMIT = 200
