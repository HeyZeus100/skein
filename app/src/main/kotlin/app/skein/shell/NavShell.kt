// skein-xtov.24.8 (AL-09a): `:app` assembles the NavDisplay shell's entries
// (ADAPTIVE_LAYOUT_SPEC.md §8.1: "features depend on keys, never on one
// another, and `:app` assembles the entry provider"). Each destination's
// entries live in its feature module; this file only wires the open vault
// into them and dispatches a key to its destination.
package app.skein.shell

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.skein.BuildConfig
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.inference.models.DeleteOutcome
import app.skein.core.model.AnswerScope
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.core.model.PersonaService
import app.skein.core.model.TimelineFilter
import app.skein.core.navigation.ChatKey
import app.skein.core.navigation.Destination
import app.skein.core.navigation.NewChatKey
import app.skein.core.navigation.NewNoteKey
import app.skein.core.navigation.ObjectKind
import app.skein.core.navigation.SettingsCategory
import app.skein.core.navigation.SettingsCategoryKey
import app.skein.core.navigation.SkeinId
import app.skein.core.navigation.TransientKey
import app.skein.core.navigation.TransientKind
import app.skein.core.navigation.destination
import app.skein.core.rag.chat.Segment
import app.skein.edition.EditionOverlay
import app.skein.edition.editionCommands
import app.skein.feature.chat.ChatBranchTreeDialog
import app.skein.feature.chat.ChatBranching
import app.skein.feature.chat.ChatCompaction
import app.skein.feature.chat.ChatInteractionMode
import app.skein.feature.chat.ChatKnowledge
import app.skein.feature.chat.ChatModelChoice
import app.skein.feature.chat.ChatModelStatus
import app.skein.feature.chat.ChatThreadMetadata
import app.skein.feature.chat.CompareModelsDialog
import app.skein.feature.chat.LocalSkills
import app.skein.feature.chat.belongsToSpace
import app.skein.feature.chat.buildConversationTree
import app.skein.feature.chat.entries.ChatDetailPlaceholder
import app.skein.feature.chat.entries.ChatEntry
import app.skein.feature.chat.entries.ChatEntryDeps
import app.skein.feature.chat.entries.ChatHandoff
import app.skein.feature.chat.entries.rememberChatHistory
import app.skein.feature.editor.entries.KnowledgeDetailPlaceholder
import app.skein.feature.editor.entries.KnowledgeEntry
import app.skein.feature.editor.entries.KnowledgeEntryDeps
import app.skein.feature.editor.entries.KnowledgePreparation
import app.skein.feature.editor.notetab.InlineAiRunner
import app.skein.feature.graph.entries.GraphEntry
import app.skein.feature.graph.entries.GraphEntryDeps
import app.skein.feature.models.ModelListItem
import app.skein.feature.models.entries.ModelsDetailPlaceholder
import app.skein.feature.models.entries.ModelsEntry
import app.skein.feature.models.entries.ModelsEntryDeps
import app.skein.feature.settings.SettingsViewModel
import app.skein.feature.settings.entries.SettingsDetailPlaceholder
import app.skein.feature.settings.entries.SettingsEntry
import app.skein.feature.settings.entries.SettingsEntryDeps
import app.skein.feature.shell.container.SkeinSpace
import app.skein.feature.shell.host.PlaceholderEntry
import app.skein.feature.shell.host.SkeinCommand
import app.skein.feature.shell.host.SkeinShellHost
import app.skein.feature.shell.host.SkeinShellState
import app.skein.feature.shell.host.SkeinWorkspaceHost
import app.skein.feature.shell.host.SkeinWorkspaceState
import app.skein.feature.shell.host.navKindsOf
import app.skein.feature.shell.host.open
import app.skein.feature.shell.host.vaultSearch
import app.skein.models.ModelImportOutcome
import app.skein.models.ModelImportState
import app.skein.models.ModelServices
import app.skein.vault.VaultSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Shared vault services with independently scoped navigation and entry state in each work area. */
@Composable
internal fun NavShell(
    session: VaultSession,
    workspace: SkeinWorkspaceState,
    settingsViewModel: SettingsViewModel,
    modifier: Modifier = Modifier,
    onNavigationReady: () -> Unit = {},
    knowledgePreparation: Flow<KnowledgePreparation> = flowOf(KnowledgePreparation()),
    deletionNotices: DocumentDeleteNotices = remember { DocumentDeleteNotices() },
) {
    val active = workspace.activeShell
    val deletions = rememberDocumentDeletion(session, listOf(workspace.primary, workspace.secondary), deletionNotices)
    val threadActions = rememberChatThreadActions(session.repository)
    val sharedHandoff = remember(session) { ChatHandoff() }
    val modelRevision = remember(session.models) { mutableIntStateOf(0) }
    var workspaceBranchTreeChatId by remember(session) { mutableStateOf<String?>(null) }
    val workspaceScope = rememberCoroutineScope()
    val allSpaces by remember(session.personaService) {
        session.personaService.observeAll()
    }.collectAsState(emptyList())
    // History items capture their shell in onOpen, even when both panes have the same selection.
    val history =
        key(active) {
            rememberChatHistory(
                session.repository,
                active,
                onDelete = deletions.coordinator::request,
                onRename = threadActions::requestRename,
                onSnooze = threadActions::requestSnooze,
                onShowBranches = { id -> workspaceBranchTreeChatId = id },
                turns = session.models?.turns,
                spaces = allSpaces,
            )
        }
    SkeinWorkspaceHost(
        workspace = workspace,
        history = history,
        spaces = rememberSpaces(session.personaService, active),
        searchEnabled = true,
        modifier = modifier,
    ) { paneShell ->
        NavShell(
            session = session,
            shell = paneShell,
            modelRevision = modelRevision,
            settingsViewModel = settingsViewModel,
            onNavigationReady = {
                if (paneShell === workspace.primary) onNavigationReady()
            },
            knowledgePreparation = knowledgePreparation,
            deletionServices = deletions,
            threadActionsState = threadActions,
            workspace = workspace,
            sharedHandoff = sharedHandoff,
            onShowBranchesGlobal = { id -> workspaceBranchTreeChatId = id },
        )
    }
    workspaceBranchTreeChatId?.let { focusId ->
        BranchTreeOverlay(
            repository = session.repository,
            focusChatId = focusId,
            onSelect = { doc -> active.open(doc) },
            onDismiss = { workspaceBranchTreeChatId = null },
        )
    }
}

@Composable
private fun BranchTreeOverlay(
    repository: app.skein.core.model.VaultRepository,
    focusChatId: String,
    onSelect: (app.skein.core.model.Document) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focusDoc by produceState<app.skein.core.model.Document?>(null, repository, focusChatId) {
        val doc = repository.getDocument(focusChatId)
        if (doc == null) {
            onDismiss()
        } else {
            value = doc
        }
    }
    val loadedFocus = focusDoc ?: return
    val spaceChats by remember(repository, loadedFocus.personaId) {
        repository.observeTimeline(
            TimelineFilter(personaId = loadedFocus.personaId, kinds = setOf(DocumentKind.CHAT)),
            limit = 300,
        )
    }.collectAsState(emptyList())
    val nodes =
        remember(spaceChats, loadedFocus) {
            val combined =
                if (spaceChats.any { it.id == loadedFocus.id }) spaceChats else spaceChats + loadedFocus
            buildConversationTree(combined, loadedFocus.id)
        }
    if (nodes.isNotEmpty()) {
        ChatBranchTreeDialog(
            nodes = nodes,
            onSelectChat = { chosenId ->
                scope.launch {
                    repository.getDocument(chosenId)?.let(onSelect)
                }
            },
            onDismiss = onDismiss,
        )
    }
}

/**
 * The NavDisplay shell over [session]; [shell] is hoisted above the vault
 * gate (§8.8). [settingsViewModel] is `:app`'s own (Activity-scoped
 * `SecurityPrefs`/`AppearancePrefs`/biometric reauthentication for the
 * recovery-key export row) — built once by `MainActivity` and handed in
 * rather than rebuilt here so this file never needs a `FragmentActivity`.
 */
@Composable
internal fun NavShell(
    session: VaultSession,
    shell: SkeinShellState,
    settingsViewModel: SettingsViewModel,
    modifier: Modifier = Modifier,
    onNavigationReady: () -> Unit = {},
    knowledgePreparation: Flow<KnowledgePreparation> = flowOf(KnowledgePreparation()),
    modelRevision: MutableIntState = remember(session.models) { mutableIntStateOf(0) },
    deletionServices: DocumentDeletionServices? = null,
    threadActionsState: ChatThreadActionsState? = null,
    workspace: SkeinWorkspaceState? = null,
    sharedHandoff: ChatHandoff? = null,
    onShowBranchesGlobal: ((String) -> Unit)? = null,
) {
    val deletions =
        deletionServices ?: rememberDocumentDeletion(session, listOf(shell), remember { DocumentDeleteNotices() })
    val threadActions = threadActionsState ?: rememberChatThreadActions(session.repository)
    val personas = session.personaService
    val handoff = sharedHandoff ?: remember(session, shell) { ChatHandoff() }
    val allSpaces by remember(personas) { personas.observeAll() }.collectAsState(emptyList())
    val defaultSpaceId by produceState<String?>(null, personas) { value = personas.default().id }
    val activeSpaceId = shell.nav.space?.value ?: defaultSpaceId
    val models = session.models
    val commandScope = rememberCoroutineScope()
    var localBranchTreeChatId by remember(session, shell) { mutableStateOf<String?>(null) }
    var compareOpen by remember(session, shell) { mutableStateOf(false) }
    val openBranchTree: (String) -> Unit = onShowBranchesGlobal ?: { id -> localBranchTreeChatId = id }
    val activeChatId =
        if (shell.nav.topLevel == Destination.CHAT) {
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
        } else {
            null
        }
    val peerNoteId = workspace?.activeNoteIdInOtherPane(workspace.paneOf(shell))
    val activeChatDoc by produceState<app.skein.core.model.Document?>(null, session.repository, activeChatId) {
        value = activeChatId?.let { session.repository.getDocument(it) }
    }
    val activePeerNote by produceState<Pair<String, String>?>(
        null,
        session.repository,
        peerNoteId,
        activeChatDoc,
        defaultSpaceId,
    ) {
        val chatSpace = activeChatDoc?.personaId ?: activeSpaceId
        value =
            peerNoteId?.let { id ->
                session.repository
                    .getDocument(id)
                    ?.takeIf { doc -> belongsToSpace(doc.personaId, chatSpace, defaultSpaceId) }
                    ?.let { doc -> doc.id to doc.title.ifBlank { "Untitled" } }
            }
    }
    val onOpenNoteBeside: ((String) -> Unit)? =
        workspace?.let { ws ->
            { docId -> ws.openBeside(ws.paneOf(shell), docId, ObjectKind.NOTE) }
        }
    val compactingChats = remember(session) { mutableSetOf<String>() }
    val compactChat: (String) -> Unit = { chatId ->
        if (compactingChats.add(chatId)) {
            commandScope.launch {
                try {
                    runCatching { ChatCompaction.compactThread(session.repository, chatId, models?.sendPipeline) }
                        .getOrNull()
                        ?.let { compacted -> shell.open(compacted) }
                } finally {
                    compactingChats.remove(chatId)
                }
            }
        }
    }
    val inlineAiRunner =
        remember(models, defaultSpaceId) {
            val pipeline = models?.sendPipeline ?: return@remember null
            InlineAiRunner { action, noteTitle, selectedText, _, docSpaceId ->
                val ownerId = "inline-ai-${UUID.randomUUID()}"
                try {
                    val prompt = "Note title: $noteTitle\n\nSelected text:\n$selectedText"
                    val buf = StringBuilder()
                    pipeline
                        .runEphemeral(
                            priorHistory = emptyList(),
                            text = prompt,
                            spaceId = docSpaceId ?: defaultSpaceId,
                            answerScope = AnswerScope.GENERAL,
                            systemInstructionOverride = action.instruction,
                            ownerId = ownerId,
                        ).collect { seg ->
                            if (seg is Segment.Text) buf.append(seg.text)
                        }
                    Result.success(buf.toString().trim())
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) { runCatching { pipeline.cancelEphemeral(ownerId) } }
                    throw cancelled
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }
    val latestOnAskInChat by rememberUpdatedState<
        (
            String,
            String,
            String?,
        ) -> Unit,
    > { noteTitle, snippet, noteSpaceId ->
        val draft = "Regarding [[$noteTitle]]:\n\n> ${snippet.trim().take(600)}\n\n"
        commandScope.launch {
            val peerShell =
                workspace?.let { ws ->
                    if (ws.splitRequested) {
                        val thisPane = ws.paneOf(shell)
                        if (thisPane == app.skein.feature.shell.host.WorkspacePane.PRIMARY) {
                            ws.secondary
                        } else {
                            ws.primary
                        }
                    } else {
                        null
                    }
                }
            val peerChatId =
                peerShell
                    ?.takeIf { it.nav.topLevel == Destination.CHAT }
                    ?.nav
                    ?.stack(Destination.CHAT)
                    ?.lastOrNull { key -> key is ChatKey || (key is TransientKey && key.kind == TransientKind.CHAT) }
                    ?.let { key ->
                        when (key) {
                            is ChatKey -> key.chatId.value
                            is TransientKey -> peerShell.nav.rawIdOf(key)
                            else -> null
                        }
                    }
            val peerChatDoc = peerChatId?.let { session.repository.getDocument(it) }
            val currentChatDoc = activeChatId?.let { session.repository.getDocument(it) }
            when {
                peerChatId != null &&
                    peerShell != null &&
                    workspace != null &&
                    peerChatDoc != null &&
                    belongsToSpace(noteSpaceId, peerChatDoc.personaId, defaultSpaceId) -> {
                    handoff.putDraft(peerChatId, draft)
                    workspace.activate(workspace.paneOf(peerShell))
                }
                activeChatId != null &&
                    currentChatDoc != null &&
                    belongsToSpace(noteSpaceId, currentChatDoc.personaId, defaultSpaceId) -> {
                    handoff.putDraft(activeChatId, draft)
                }
                else -> {
                    val targetSpace =
                        noteSpaceId
                            ?.takeIf { it != defaultSpaceId }
                            ?.let { SkeinId.parse(it) }
                    val draftId = SkeinId.random()
                    handoff.putDraft(draftId.value, draft)
                    shell.navigate { state ->
                        val spaced = if (state.space != targetSpace) switchSpace(state, targetSpace) else state
                        goTo(spaced, NewChatKey(draftId))
                    }
                }
            }
        }
    }
    val knowledge =
        remember(session, knowledgePreparation, deletions, inlineAiRunner) {
            KnowledgeEntryDeps(
                session.repository,
                session.indexStore,
                personas.observeAll(),
                preparation = knowledgePreparation,
                onDelete = deletions.coordinator::request,
                noteDeletions = deletions.notes,
                inlineAiRunner = inlineAiRunner,
                onAskInChat = { title, snippet, space -> latestOnAskInChat(title, snippet, space) },
            )
        }
    val history =
        rememberChatHistory(
            session.repository,
            shell,
            onDelete = deletions.coordinator::request,
            onRename = threadActions::requestRename,
            onSnooze = threadActions::requestSnooze,
            onShowBranches = openBranchTree,
            turns = session.models?.turns,
            spaces = allSpaces,
        )
    val modelVersion = modelRevision.intValue
    val editionModels by remember(models) {
        models?.editionModels ?: MutableStateFlow(emptyList())
    }.collectAsState()
    val preferredEditionId by remember(models) {
        models?.preferredEditionModelId ?: MutableStateFlow(null)
    }.collectAsState()
    // App-owned imports and unlock adoption can finish while Chat remains visible.
    val hasLocalModel by produceState(false, models, modelVersion, shell.nav.topLevel) {
        value = models?.registry?.default() != null
    }
    val hasModel = hasLocalModel || editionModels.isNotEmpty()
    val modelStatusFlow =
        remember(models, modelVersion) {
            models?.let { chatModelStatuses(it.engineStatus, it.registry) }
                ?: flowOf(ChatModelStatus.Unavailable)
        }
    val modelStatus by key(models, modelVersion) {
        modelStatusFlow.collectAsState(ChatModelStatus.Unavailable)
    }
    val graph = remember(session) { GraphEntryDeps(session.repository, session.indexStore) }
    val modelsDeps = rememberModelsEntryDeps(models, shell, modelVersion) { modelRevision.intValue++ }
    val composerModels =
        remember(modelsDeps.models, editionModels, preferredEditionId) {
            val activeEditionId =
                preferredEditionId?.takeIf { id -> editionModels.any { it.id == id } }
                    ?: if (modelsDeps.models.none { it.isDefault }) editionModels.firstOrNull()?.id else null
            val localChoices =
                modelsDeps.models.map { item ->
                    ChatModelChoice(
                        id = item.id,
                        displayName = item.displayName,
                        isSelected = activeEditionId == null && item.isDefault,
                        isLoaded = item.isLoaded,
                    )
                }
            val remoteChoices =
                editionModels.map { item ->
                    item.copy(isSelected = item.id == activeEditionId)
                }
            localChoices + remoteChoices
        }
    val chat =
        ChatEntryDeps(
            repository = session.repository,
            knowledge = knowledge,
            sendPipeline = models?.sendPipeline,
            hasModel = hasModel,
            handoff = handoff,
            importService = session.importService,
            history = history,
            turns = models?.turns,
            drafts = models?.drafts,
            defaultSpaceId = defaultSpaceId,
            modelStatus = modelStatus,
            availableModels = composerModels,
            onSelectDefaultModel = { selectedId ->
                if (editionModels.any { it.id == selectedId }) {
                    models?.selectPreferredEditionModel(selectedId)
                } else {
                    models?.selectPreferredEditionModel(null)
                    modelsDeps.onSetDefault(selectedId)
                }
            },
            onManageModels = { shell.navigate { switchTo(it, Destination.MODELS) } },
            onDelete = deletions.coordinator::request,
            onRenameChat = threadActions::requestRename,
            onSnoozeChat = threadActions::requestSnooze,
            tempChat = models?.tempChat,
            activePeerNote = activePeerNote,
            onOpenNoteBeside = onOpenNoteBeside,
            onShowBranches = openBranchTree,
            onCompactChat = compactChat,
            enableInteractionModes = true,
        )
    val folderImport = rememberFolderImportControls(personas)
    val settings =
        remember(settingsViewModel, folderImport) {
            SettingsEntryDeps(
                settingsViewModel,
                "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                folderImport,
            )
        }
    val skillNotes by remember(session.repository, activeSpaceId) {
        session.repository.observeTimeline(
            TimelineFilter(personaId = activeSpaceId, kinds = setOf(DocumentKind.NOTE)),
            limit = 200,
        )
    }.collectAsState(emptyList())
    val localSkills =
        remember(skillNotes, activeSpaceId) {
            LocalSkills.parseAll(skillNotes.filter { it.personaId == activeSpaceId })
        }
    val commands =
        remember(shell, session.repository, activeChatId, localSkills, handoff, threadActions, models) {
            buildList {
                add(
                    SkeinCommand(
                        id = "new-chat",
                        slash = "/new",
                        title = "New chat",
                        description = "Start a fresh conversation",
                        icon = SkeinIcons.NewChat,
                        onRun = { shell.navigate { goTo(it, NewChatKey(SkeinId.random())) } },
                    ),
                )
                add(
                    SkeinCommand(
                        id = "temp-chat",
                        slash = "/temp",
                        title = "Temporary chat",
                        description = "Incognito chat — not saved, clears on close or lock",
                        icon = SkeinIcons.Lock,
                        onRun = { shell.navigate { openTempChat(it) } },
                    ),
                )
                add(
                    SkeinCommand(
                        id = "new-note",
                        slash = "/note",
                        title = "New note",
                        description = "Create a note in Knowledge",
                        icon = SkeinIcons.NewNote,
                        onRun = { shell.navigate { goTo(it, NewNoteKey(SkeinId.random())) } },
                    ),
                )
                if (activeChatId != null) {
                    add(
                        SkeinCommand(
                            id = "plan-mode",
                            slash = "/plan",
                            title = "Plan mode",
                            description = "Ask clarifying questions and emit a plan card before editing",
                            icon = SkeinIcons.Check,
                            onRun = {
                                commandScope.launch {
                                    runCatching {
                                        val doc = session.repository.getDocument(activeChatId) ?: return@launch
                                        val next =
                                            if (ChatThreadMetadata.interactionMode(doc) == ChatInteractionMode.PLAN) {
                                                ChatInteractionMode.CHAT
                                            } else {
                                                ChatInteractionMode.PLAN
                                            }
                                        ChatThreadMetadata.setInteractionMode(session.repository, activeChatId, next)
                                    }
                                }
                            },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "agent-mode",
                            slash = "/agent",
                            title = "Vault agent mode",
                            description = "Multi-step read-only vault search with note-edit diff review",
                            icon = SkeinIcons.AiOutput,
                            onRun = {
                                commandScope.launch {
                                    runCatching {
                                        val doc = session.repository.getDocument(activeChatId) ?: return@launch
                                        val next =
                                            if (ChatThreadMetadata.interactionMode(doc) == ChatInteractionMode.AGENT) {
                                                ChatInteractionMode.CHAT
                                            } else {
                                                ChatInteractionMode.AGENT
                                            }
                                        ChatThreadMetadata.setInteractionMode(session.repository, activeChatId, next)
                                    }
                                }
                            },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "compact-chat",
                            slash = "/compact",
                            title = "Compact thread",
                            description = "Summarize earlier turns into a clean linked branch",
                            icon = SkeinIcons.Context,
                            onRun = { compactChat(activeChatId) },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "branch-tree",
                            slash = "/branches",
                            title = "Branch tree",
                            description = "View and jump between forked, compacted, and side threads",
                            icon = SkeinIcons.Graph,
                            onRun = { openBranchTree(activeChatId) },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "side-chat",
                            slash = "/side",
                            title = "Side chat",
                            description = "Open a scratch sub-chat linked to this conversation",
                            icon = SkeinIcons.Chat,
                            onRun = { shell.requestSideChat() },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "fork-chat",
                            slash = "/fork",
                            title = "Branch chat",
                            description = "Fork this conversation into a new branch",
                            icon = SkeinIcons.NewChat,
                            onRun = {
                                commandScope.launch {
                                    runCatching { ChatBranching.forkUpTo(session.repository, activeChatId, null) }
                                        .getOrNull()
                                        ?.let { forked -> shell.open(forked) }
                                }
                            },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "find-in-chat",
                            slash = "/find",
                            title = "Find in chat",
                            description = "Search messages in this conversation",
                            icon = SkeinIcons.Search,
                            onRun = { shell.requestChatFind() },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "toggle-knowledge",
                            slash = "/knowledge",
                            title = "Toggle Knowledge",
                            description = "Turn Knowledge search on or off for this chat",
                            icon = SkeinIcons.Context,
                            onRun = {
                                commandScope.launch {
                                    runCatching {
                                        val doc = session.repository.getDocument(activeChatId) ?: return@launch
                                        ChatKnowledge.setEnabled(
                                            session.repository,
                                            activeChatId,
                                            !ChatKnowledge.enabled(doc),
                                        )
                                    }
                                }
                            },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "rename-chat",
                            slash = "/rename",
                            title = "Rename chat",
                            description = "Give this conversation a new title",
                            icon = SkeinIcons.Rename,
                            onRun = { threadActions.requestRename(activeChatId) },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "snooze-chat",
                            slash = "/snooze",
                            title = "Snooze chat",
                            description = "Defer this conversation to the Snoozed group",
                            icon = SkeinIcons.Retry,
                            onRun = { threadActions.requestSnooze(activeChatId) },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "pin-chat",
                            slash = "/pin",
                            title = "Pin or unpin chat",
                            description = "Keep this chat at the top of the sidebar",
                            icon = SkeinIcons.Pin,
                            onRun = {
                                commandScope.launch {
                                    runCatching {
                                        val doc = session.repository.getDocument(activeChatId) ?: return@launch
                                        ChatThreadMetadata.setPinned(
                                            session.repository,
                                            activeChatId,
                                            !ChatThreadMetadata.isPinned(doc),
                                        )
                                    }
                                }
                            },
                        ),
                    )
                    add(
                        SkeinCommand(
                            id = "archive-chat",
                            slash = "/archive",
                            title = "Archive or unarchive chat",
                            description = "Move this chat to or from Archived",
                            icon = SkeinIcons.Check,
                            onRun = {
                                commandScope.launch {
                                    runCatching {
                                        val doc = session.repository.getDocument(activeChatId) ?: return@launch
                                        ChatThreadMetadata.setArchived(
                                            session.repository,
                                            activeChatId,
                                            !ChatThreadMetadata.isArchived(doc),
                                        )
                                    }
                                }
                            },
                        ),
                    )
                }
                if (models?.sendPipeline != null) {
                    add(
                        SkeinCommand(
                            id = "compare-models",
                            slash = "/compare",
                            title = "Compare models",
                            description = "Run one prompt side by side across two models or settings",
                            icon = SkeinIcons.Split,
                            onRun = { compareOpen = true },
                        ),
                    )
                }
                add(
                    SkeinCommand(
                        id = "create-skill",
                        slash = "/create-skill",
                        title = "Create skill note",
                        description = "Add a local Markdown slash-command skill in Knowledge",
                        icon = SkeinIcons.AiOutput,
                        onRun = {
                            commandScope.launch {
                                runCatching {
                                    session.repository.createDocument(
                                        NewDocument(
                                            kind = DocumentKind.NOTE,
                                            title = LocalSkills.STARTER_SKILL_TITLE,
                                            bodyMd = LocalSkills.STARTER_SKILL_BODY,
                                            personaId = shell.nav.space?.value,
                                            frontmatter = LocalSkills.STARTER_SKILL_FRONTMATTER,
                                        ),
                                    )
                                }.getOrNull()?.let { created -> shell.open(created) }
                            }
                        },
                    ),
                )
                add(
                    SkeinCommand(
                        id = "models",
                        slash = "/models",
                        title = "Models",
                        description = "Choose or import on-device models",
                        icon = SkeinIcons.Model,
                        onRun = { shell.navigate { switchTo(it, Destination.MODELS) } },
                    ),
                )
                add(
                    SkeinCommand(
                        id = "knowledge",
                        slash = "/notes",
                        title = "Knowledge",
                        description = "Browse notes and imported files",
                        icon = SkeinIcons.Knowledge,
                        onRun = { shell.navigate { switchTo(it, Destination.KNOWLEDGE) } },
                    ),
                )
                add(
                    SkeinCommand(
                        id = "graph",
                        slash = "/graph",
                        title = "Graph",
                        description = "Explore links between your notes",
                        icon = SkeinIcons.Graph,
                        onRun = { shell.navigate { switchTo(it, Destination.GRAPH) } },
                    ),
                )
                add(
                    SkeinCommand(
                        id = "import-folder",
                        slash = "/import",
                        title = "Import a folder",
                        description = "Import Markdown notes into a Space",
                        icon = SkeinIcons.ImportFile,
                        onRun = {
                            shell.navigate { goTo(it, SettingsCategoryKey(SettingsCategory.KNOWLEDGE_AND_SEARCH)) }
                        },
                    ),
                )
                add(
                    SkeinCommand(
                        id = "settings",
                        slash = "/settings",
                        title = "Settings",
                        description = "Privacy, appearance, and Knowledge settings",
                        icon = SkeinIcons.Settings,
                        onRun = { shell.navigate { switchTo(it, Destination.SETTINGS) } },
                    ),
                )
                addAll(editionCommands())
                localSkills.forEach { skill ->
                    add(
                        SkeinCommand(
                            id = "skill-${skill.docId}",
                            slash = skill.slash,
                            title = skill.title,
                            description = skill.description,
                            icon = SkeinIcons.AiOutput,
                            onRun = {
                                if (activeChatId != null) {
                                    handoff.putDraft(activeChatId, skill.promptTemplate)
                                } else {
                                    val draftId = SkeinId.random()
                                    handoff.putDraft(draftId.value, skill.promptTemplate)
                                    shell.navigate { goTo(it, NewChatKey(draftId)) }
                                }
                            },
                        ),
                    )
                }
            }
        }
    val kinds =
        remember(session) { navKindsOf(session.repository) { personas.observeAll().first().map { it.id } } }
    SkeinShellHost(
        shell = shell,
        resolveKinds = kinds,
        modifier = modifier,
        onNavigationReady = onNavigationReady,
        history = history,
        spaces = rememberSpaces(personas, shell),
        search = remember(session) { vaultSearch(session.repository) },
        commands = commands,
        overlay = {
            DocumentDeleteUi(deletions.coordinator)
            ChatThreadActionsUi(threadActions)
            EditionOverlay(session)
            localBranchTreeChatId?.let { focusId ->
                BranchTreeOverlay(
                    repository = session.repository,
                    focusChatId = focusId,
                    onSelect = { doc -> shell.open(doc) },
                    onDismiss = { localBranchTreeChatId = null },
                )
            }
            if (compareOpen) {
                val pipeline = models?.sendPipeline
                if (pipeline != null) {
                    CompareModelsDialog(
                        vaultRepository = session.repository,
                        sendPipeline = pipeline,
                        availableModels = composerModels,
                        spaceId = activeSpaceId,
                        onKeepResult = { created -> shell.open(created) },
                        onDismiss = { compareOpen = false },
                        cleanupScope = commandScope,
                    )
                }
            }
        },
        detailPlaceholder = { destination ->
            when (destination) {
                Destination.CHAT -> ChatDetailPlaceholder(shell, chat)
                Destination.KNOWLEDGE -> KnowledgeDetailPlaceholder(shell)
                Destination.MODELS -> ModelsDetailPlaceholder()
                Destination.SETTINGS -> SettingsDetailPlaceholder(settings)
                else -> PlaceholderEntry(null)
            }
        },
    ) { key ->
        when (key.destination) {
            Destination.CHAT -> ChatEntry(key, shell, chat)
            Destination.KNOWLEDGE -> KnowledgeEntry(key, shell, knowledge)
            Destination.GRAPH -> GraphEntry(key, shell, graph)
            Destination.MODELS -> ModelsEntry(key, shell, modelsDeps)
            Destination.SETTINGS -> SettingsEntry(key, shell, settings)
            else -> PlaceholderEntry(key)
        }
    }
}

/**
 * skein-xtov.24.9 (AL-09b): the live registry snapshot plus set-default/
 * delete — the exact [app.skein.core.inference.models.ModelManager] calls
 * the old `/models` overlay used, unchanged (LC-27: a delete refusal is
 * shown, never swallowed). skein-xtov.24.23 (AL-09c): plus the retired
 * `/import model` — the same picker, one import at a time, import then set
 * default then refresh the manifest cache — with its progress and result in
 * the Models list instead of a row over the composer (IA §4). The import runs
 * in the app-owned foreground import coordinator; this composition only observes it.
 */
@Composable
private fun rememberModelsEntryDeps(
    models: ModelServices?,
    shell: SkeinShellState,
    version: Int,
    onModelsChanged: () -> Unit,
): ModelsEntryDeps {
    var localActionMessage by remember(models) { mutableStateOf<String?>(null) }
    val importStates =
        remember(models) {
            models?.imports?.state
                ?: MutableStateFlow<ModelImportState>(ModelImportState.Idle)
        }
    val importState by importStates.collectAsState()
    val importProgress = (importState as? ModelImportState.Running)?.fraction
    val scope = rememberCoroutineScope()
    // skein-gg11.18: a sealed copy whose registration was lost (the vault locked mid-import) is
    // registered again at unlock by ModelServices; refresh the list and say so, since the user never saw it land.
    LaunchedEffect(models) {
        val services = models ?: return@LaunchedEffect
        services.rescued.collect { ids ->
            if (ids.isNotEmpty()) {
                onModelsChanged()
                // A friendly name, never the raw model id (DESIGN_SYSTEM.md §11.5).
                val names =
                    ids.mapNotNull { id ->
                        services.registry
                            .get(id)
                            ?.model
                            ?.name
                    }
                if (names.isNotEmpty()) localActionMessage = "Registered ${names.joinToString()} from an earlier import"
            }
        }
    }
    // A success clears itself; a failure or a running import stays until dismissed.
    LaunchedEffect(localActionMessage) {
        val text = localActionMessage ?: return@LaunchedEffect
        if (TRANSIENT_PREFIXES.any(text::startsWith)) {
            delay(STATUS_AUTO_DISMISS_MILLIS)
            if (localActionMessage == text) localActionMessage = null
        }
    }
    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val services = models
            if (uri == null || services == null) return@rememberLauncherForActivityResult
            val imports = services.imports ?: return@rememberLauncherForActivityResult
            if (!imports.startImport(uri)) {
                localActionMessage =
                    if (imports.state.value is ModelImportState.Running) {
                        IMPORT_RUNNING
                    } else {
                        "Couldn't start the import. Try again while the app is open."
                    }
            }
        }
    LaunchedEffect(models, importState) {
        val result = importState as? ModelImportState.Done ?: return@LaunchedEffect
        onModelsChanged()
        if (result.outcome == ModelImportOutcome.IMPORTED) {
            delay(STATUS_AUTO_DISMISS_MILLIS)
            models?.imports?.dismissResult(result)
        }
    }
    // Current import state takes precedence over a replayed rescue lookup finishing later.
    val actionMessage =
        when (val state = importState) {
            ModelImportState.Idle -> localActionMessage
            is ModelImportState.Running ->
                state.fraction?.let { "Importing model… ${(it * 100).toInt()}%" }
                    ?: "Importing model…"
            is ModelImportState.Done ->
                when (state.outcome) {
                    ModelImportOutcome.IMPORTED -> "Imported model and set as default"
                    ModelImportOutcome.SAVED_FOR_UNLOCK -> "Model copied. Unlock to finish registration."
                    ModelImportOutcome.REFUSED -> "Couldn't import the model. Choose a different file and try again."
                    ModelImportOutcome.FAILED -> "The import stopped. Choose the file again to retry."
                }
        }
    // Re-read on every destination switch as well: an import can finish while Models is not showing.
    val items by
        produceState(initialValue = emptyList<ModelListItem>(), models, version, shell.nav.topLevel) {
            value =
                models?.let { services ->
                    val defaultId = services.registry.default()
                    services.registry.list().map { record ->
                        ModelListItem(
                            id = record.model.id,
                            displayName = record.model.name,
                            sizeBytes = record.model.sizeBytes,
                            licenseSpdx = record.licenseSpdx ?: "UNKNOWN",
                            isDefault = record.model.id == defaultId,
                            isLoaded = services.isLoaded(record.model.id),
                        )
                    }
                } ?: emptyList()
        }
    return ModelsEntryDeps(
        models = items,
        onSetDefault = { id ->
            scope.launch {
                models?.manager?.setDefault(id)
                onModelsChanged()
            }
        },
        onDelete = { id ->
            scope.launch {
                val name = items.firstOrNull { it.id == id }?.displayName ?: id
                if (models?.manager?.delete(id) is DeleteOutcome.Refused) {
                    localActionMessage = "Couldn't delete “$name”. It's in use right now. Try again in a moment."
                }
                models?.manifestCache?.refresh()
                onModelsChanged()
            }
        },
        actionMessage = actionMessage,
        onDismissActionMessage = {
            localActionMessage = null
            (importState as? ModelImportState.Done)?.let { models?.imports?.dismissResult(it) }
        },
        onImport =
            models?.let {
                {
                    // One import at a time: a second pick while one runs would race the same staging directory.
                    if (models.imports?.state?.value is ModelImportState.Running) {
                        localActionMessage = IMPORT_RUNNING
                    } else {
                        importLauncher.launch(arrayOf("application/octet-stream", "*/*"))
                    }
                }
            },
        importProgress = importProgress,
    )
}

private const val IMPORT_RUNNING = "An import is already running — wait for it to finish"

/** The messages that clear themselves after [STATUS_AUTO_DISMISS_MILLIS]. */
private val TRANSIENT_PREFIXES = listOf("Imported ", "Registered ", IMPORT_RUNNING)

private const val STATUS_AUTO_DISMISS_MILLIS = 6_000L

/**
 * The Space switcher's rows (IA §8b): every persona, the current Space selected
 * (no id in the state is the default Space). The switcher shows only from two.
 */
@Composable
private fun rememberSpaces(
    personas: PersonaService,
    shell: SkeinShellState,
): List<SkeinSpace> {
    val all by remember(personas) { personas.observeAll() }.collectAsState(emptyList())
    val defaultId by produceState<String?>(null, personas, all) { value = personas.default().id }
    val current = shell.nav.space?.value ?: defaultId
    return all.map { persona ->
        SkeinSpace(
            id = persona.id,
            name = persona.name,
            isSelected = persona.id == current,
            onSelect = {
                val space = if (persona.id == defaultId) null else SkeinId.parse(persona.id)
                shell.navigate { switchSpace(it, space) }
            },
        )
    }
}
