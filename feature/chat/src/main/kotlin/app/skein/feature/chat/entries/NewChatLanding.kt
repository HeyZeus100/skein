// skein-xtov.24.8 (AL-09a): the landing, "What are you working on?"
// (ADAPTIVE_LAYOUT_SPEC.md §4.1; CHAT_UX_SPEC.md §11; IA §3.7). It is an
// unsaved new chat: no chat document exists until the first send, which
// creates it and hands the message to the new chat's screen (§11.4).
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.ChatDraftKey
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.core.navigation.ChatHomeKey
import app.skein.core.navigation.NewChatKey
import app.skein.core.navigation.ObjectKind
import app.skein.core.navigation.SkeinId
import app.skein.core.navigation.SkeinKey
import app.skein.feature.chat.ChatBottomBar
import app.skein.feature.chat.ChatKnowledge
import app.skein.feature.chat.ChatModelIndicator
import app.skein.feature.chat.DraftLoadNotice
import app.skein.feature.chat.HingeSafeChatControls
import app.skein.feature.chat.drafts.rememberDraftComposerState
import app.skein.feature.chat.importAttachment
import app.skein.feature.editor.autocomplete.Suggestion
import app.skein.feature.shell.host.EntryAction
import app.skein.feature.shell.host.EntryTopBar
import app.skein.feature.shell.host.LocalSkeinWindowLayout
import app.skein.feature.shell.host.SkeinShellState
import app.skein.feature.shell.host.entryBottomObstruction
import app.skein.feature.shell.layout.SkeinPosture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * [key] is the entry showing it (the Chat root in a drawer, or a pushed
 * [app.skein.core.navigation.NewChatKey]); null when it is the Conversations
 * pane's detail placeholder, which has no navigation icon.
 *
 * ponytail: the composer's draft is composition state until AL-10's DraftStore,
 * and "Import file" waits for the Knowledge import flow (KNOWLEDGE_UX_SPEC.md §9.2).
 */
@Composable
internal fun NewChatLanding(
    key: SkeinKey?,
    shell: SkeinShellState,
    deps: ChatEntryDeps,
) {
    val layout = LocalSkeinWindowLayout.current
    val repository = deps.repository
    val scope = rememberCoroutineScope()
    val spaceId = (shell.nav.space?.value ?: deps.defaultSpaceId)?.takeIf { SkeinId.parse(it) != null }
    // The root has one stable, encrypted draft per Space, including process restoration.
    val handoffId = (key as? NewChatKey)?.draftId?.value ?: shell.rootDraftId
    val draftKey = spaceId?.let { ChatDraftKey.New(it, handoffId) }
    val composer =
        if (deps.drafts != null &&
            draftKey != null
        ) {
            rememberDraftComposerState(deps.drafts, draftKey)
        } else {
            null
        }
    var insertSeq by remember(handoffId) { mutableIntStateOf(0) }
    var insertedText by remember(handoffId) { mutableStateOf<Pair<Int, String>?>(null) }
    val draftSignal by deps.handoff.draftSignal.collectAsState()
    LaunchedEffect(handoffId, draftSignal) {
        deps.handoff.takeDraft(handoffId)?.let { prefill ->
            insertSeq++
            insertedText = insertSeq to prefill
        }
    }
    var sending by remember(draftKey) { mutableStateOf(false) }
    var sendFailed by remember(draftKey) { mutableStateOf(false) }
    val knowledgeEnabled = draftKey?.let { shell.newChatKnowledgeEnabled(it.spaceId, it.draftId) } ?: true
    val density = LocalDensity.current
    var paneHeight by remember { mutableIntStateOf(0) }
    var headerHeight by remember { mutableIntStateOf(0) }
    var paneBounds by remember { mutableStateOf(Rect.Zero) }
    Column(
        Modifier
            .fillMaxSize()
            .testTag(ChatEntryTestTags.LANDING)
            .onSizeChanged { paneHeight = it.height }
            .onGloballyPositioned { paneBounds = it.boundsInWindow() },
    ) {
        val maxHeight = with(density) { paneHeight.toDp() }
        val composerMaxHeight =
            maxHeight * 0.6f - entryBottomObstruction() -
                with(density) { headerHeight.toDp() }
        Column(Modifier.fillMaxSize()) {
            // As the placeholder beside Conversations it follows the Chat root's rule: no navigation icon.
            Column(Modifier.onSizeChanged { headerHeight = it.height }) {
                shell.EntryTopBar(key ?: ChatHomeKey, "New chat") {
                    if (deps.tempChat != null) {
                        EntryAction(
                            icon = SkeinIcons.Lock,
                            label = "Temporary chat",
                            modifier = Modifier.testTag("new_chat_temp_action"),
                        ) {
                            shell.navigate { openTempChat(it) }
                        }
                    }
                }
            }
            // T3 Code's start: an empty page and the composer. Recent chats live in the sidebar.
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = SkeinSpacing.space16),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Column(
                    Modifier.widthIn(max = SkeinSize.readingMax).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        "What are you working on?",
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (!deps.hasModel) NoModelNotice(shell)
                }
            }
            val pipeline = deps.sendPipeline
            if (pipeline != null && deps.hasModel) {
                HingeSafeChatControls(
                    contentTopInWindow = with(density) { (paneBounds.top + headerHeight).toDp() },
                    bottomInWindow = with(density) { paneBounds.bottom.toDp() },
                    hinge = (layout.posture as? SkeinPosture.Tabletop)?.hinge,
                ) {
                    DraftLoadNotice(composer)
                    if (sendFailed) {
                        Text("Couldn't send this message. Try again.", Modifier.padding(SkeinSpacing.space16))
                    }
                    ChatBottomBar(
                        isGenerating = false,
                        composerState = composer,
                        maxHeight = composerMaxHeight,
                        enabled = !sending && draftKey != null && (deps.turns == null || composer != null),
                        onSend = { text ->
                            val origin = shell.nav
                            val selectedSpace = origin.space?.value
                            val useKnowledge = knowledgeEnabled
                            val turns = deps.turns
                            if (turns != null) {
                                val snapshot = composer?.snapshot
                                if (snapshot != null &&
                                    draftKey != null &&
                                    !sending &&
                                    draftKey.spaceId == (selectedSpace ?: deps.defaultSpaceId)
                                ) {
                                    sending = true
                                    sendFailed = false
                                    val selectedModelId = deps.availableModels.firstOrNull { it.isSelected }?.id
                                    val committed =
                                        turns.enqueueNew(
                                            draftKey,
                                            snapshot.version,
                                            snapshot.draft.text,
                                            provisionalTitle(snapshot.draft.text, deps.knowledge.clock()),
                                            knowledgeEnabled = useKnowledge,
                                            modelId = selectedModelId,
                                        )
                                    scope.launch {
                                        try {
                                            val chatId = committed.await()
                                            if (shell.nav ===
                                                origin
                                            ) {
                                                shell.navigate { openDocument(it, chatId, ObjectKind.CHAT) }
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            sendFailed = true
                                        } finally {
                                            sending = false
                                        }
                                    }
                                }
                            } else {
                                scope.launch {
                                    // §11.4: create on first send; the new chat's screen sends the message.
                                    val chat =
                                        repository.createDocument(
                                            NewDocument(
                                                DocumentKind.CHAT,
                                                provisionalTitle(text, deps.knowledge.clock()),
                                                bodyMd = "",
                                                personaId = selectedSpace,
                                                frontmatter =
                                                    JsonObject(mapOf(ChatKnowledge.KEY to JsonPrimitive(useKnowledge))),
                                            ),
                                        )
                                    deps.handoff.put(chat.id, text)
                                    shell.navigate { openDocument(it, chat.id, ObjectKind.CHAT) }
                                }
                            }
                        },
                        onCancel = {},
                        onSlashCommand = { shell.openSearch("/") },
                        wikilinkSuggest = { query -> repository.searchTitles(query).map { Suggestion(it.title) } },
                        onAttach = { name, mime, input ->
                            val personaId = shell.nav.space?.value
                            deps.importService?.let { importAttachment(it, name, mime, input, personaId) }
                        },
                        insertedText = insertedText,
                        modifier = Modifier.fillMaxWidth(),
                        controls = {
                            NewChatKnowledgeToggle(
                                checked = knowledgeEnabled,
                                enabled = !sending && draftKey != null,
                                onCheckedChange = { enabled ->
                                    draftKey?.let { shell.setNewChatKnowledgeEnabled(it.spaceId, it.draftId, enabled) }
                                },
                            )
                            val selectedDefault = deps.availableModels.firstOrNull { it.isSelected }
                            ChatModelIndicator(
                                deps.modelStatus,
                                Modifier.weight(1f, fill = false),
                                compact = true,
                                selectedModelName = selectedDefault?.displayName,
                                availableModels = deps.availableModels,
                                onSelectModel = deps.onSelectDefaultModel,
                                onManageModels = deps.onManageModels,
                            )
                        },
                    )
                }
            }
        }
    }
}

internal const val NEW_CHAT_KNOWLEDGE_TEST_TAG = "new_chat_knowledge_toggle"

/** The same chip a conversation shows, here as a switch: it sits inside the composer card. */
@Composable
private fun NewChatKnowledgeToggle(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    val label = if (checked) "Knowledge on" else "Knowledge off"
    // The touch target is the full 48 dp; the visible chip inside matches the conversation's chip.
    Box(
        modifier =
            modifier
                .padding(end = SkeinSpacing.space4)
                .heightIn(min = SkeinSize.touchTarget)
                .testTag(NEW_CHAT_KNOWLEDGE_TEST_TAG)
                .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
                .semantics {
                    stateDescription =
                        if (checked) "Search your notes and files" else "Use the model's general knowledge"
                },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier =
                Modifier
                    .height(CHIP_HEIGHT)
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

private val CHIP_HEIGHT = 32.dp

/**
 * CHAT_UX_SPEC.md §13.1's provisional title, deterministic and without a model
 * call: the first sentence (two if the first is under three words), Markdown and
 * `[[ ]]` stripped, cut at 48 characters on a word boundary, never "Chat".
 * ponytail: a bare URL is not reduced to its host yet (LC-22 owns titles).
 */
internal fun provisionalTitle(
    message: String,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val plain =
        message
            .trim()
            .replace(LEADING_COMMAND, "")
            .replace(CODE_FENCE, " ")
            .replace(WIKILINK, "$1")
            .replace(LIST_MARKER, "")
            .replace(MARKDOWN_MARKS, "")
    val sentences = plain.split(SENTENCE_END).map(String::trim).filter(String::isNotEmpty)
    var title = sentences.firstOrNull().orEmpty()
    if (title.split(' ').size < MIN_WORDS && sentences.size > 1) title += " " + sentences[1]
    title = title.replace(WHITESPACE, " ").trim()
    if (title.length > TITLE_MAX) {
        val cut = title.lastIndexOf(' ', TITLE_MAX)
        title = title.take(if (cut >= TITLE_MAX * 6 / 10) cut else TITLE_MAX)
    }
    title = title.trimEnd('.', ',', ';', ':', '!', ' ').replaceFirstChar { it.uppercase(locale) }
    if (title.isNotEmpty()) return title
    val at = Instant.ofEpochMilli(nowMillis).atZone(zone)
    return "Chat from " + at.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale))
}

private val LEADING_COMMAND = Regex("""^/\S+\s*""")
private val CODE_FENCE = Regex("(?s)```.*?(```|$)")
private val WIKILINK = Regex("""\[\[([^\]|]+)(\|[^\]]*)?]]""")
private val LIST_MARKER = Regex("""(?m)^\s*([-*+]|\d+\.)\s+""")
private val MARKDOWN_MARKS = Regex("""[*_`#>]""")
private val SENTENCE_END = Regex("""(?<=[.?!])\s+|\n+""")
private val WHITESPACE = Regex("""\s+""")
private const val MIN_WORDS = 3
private const val TITLE_MAX = 48
