// skein-xtov.24.23 (AL-09c): unified search & `/` slash-command palette
// (T3 Code-style quick actions + vault title/body search). The drawer's
// "Search or run a command" row, Knowledge's ⌕, and typing `/` in the chat
// composer open it over the shell.
package app.skein.feature.shell.host

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import app.skein.core.designsystem.components.SkeinListRow
import app.skein.core.designsystem.components.SkeinSectionHeader
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.VaultRepository
import app.skein.feature.shell.input.SecureTextField
import kotlinx.coroutines.delay

object SkeinSearchTestTags {
    const val OVERLAY = "skein_search_overlay"
    const val FIELD = "skein_search_field"
    const val RESULTS = "skein_search_results"
    const val NO_MATCHES = "skein_search_no_matches"

    fun commandRow(id: String): String = "skein_command_$id"
}

/** One offline action runnable from the `/` command palette or search overlay. */
data class SkeinCommand(
    val id: String,
    val slash: String,
    val title: String,
    val description: String,
    @DrawableRes val icon: Int,
    val onRun: () -> Unit,
)

/** Matches commands by slash prefix, slash substring, title, or description. */
internal fun filterCommands(
    commands: List<SkeinCommand>,
    rawQuery: String,
): List<SkeinCommand> {
    if (commands.isEmpty()) return emptyList()
    val trimmed = rawQuery.trim()
    if (trimmed.isEmpty() || trimmed == "/") return commands
    val slashMode = trimmed.startsWith("/")
    val needle = trimmed.removePrefix("/").lowercase()
    val scored =
        commands.mapNotNull { cmd ->
            val slashBody = cmd.slash.removePrefix("/").lowercase()
            val titleLower = cmd.title.lowercase()
            val descLower = cmd.description.lowercase()
            val rank =
                when {
                    slashBody == needle -> 0
                    slashBody.startsWith(needle) -> 1
                    titleLower.startsWith(needle) -> 2
                    slashBody.contains(needle) -> 3
                    titleLower.contains(needle) -> 4
                    !slashMode && descLower.contains(needle) -> 5
                    slashMode && descLower.contains(needle) -> 5
                    else -> null
                }
            rank?.let { it to cmd }
        }
    return scored.sortedBy { it.first }.map { it.second }
}

/** The command bar's search over [repository]: title matches, then body matches not already listed. */
fun vaultSearch(repository: VaultRepository): suspend (String) -> List<Document> =
    { query ->
        val titles = repository.searchTitles(query)
        val ids = titles.mapTo(HashSet()) { it.id }
        titles + repository.searchBodies(query).map { it.document }.filterNot { it.id in ids }
    }

/**
 * Full height, at most [SkeinSize.paletteMaxWidth] wide, over the shell; Back
 * or ✕ closes it. The query is composition state only: typed text never goes
 * into the saved-state Bundle (spec §7.2).
 */
@Composable
internal fun SkeinSearchOverlay(
    search: suspend (String) -> List<Document>,
    onOpen: (Document) -> Unit,
    onDismiss: () -> Unit,
    initialQuery: String = "",
    commands: List<SkeinCommand> = emptyList(),
) {
    var queryValue by remember(initialQuery) {
        mutableStateOf(TextFieldValue(initialQuery, selection = TextRange(initialQuery.length)))
    }
    val query = queryValue.text
    val trimmed = query.trim()
    val slashMode = trimmed.startsWith("/")
    val matchedCommands = remember(commands, query) { filterCommands(commands, query) }
    // Null while a document search is pending, so "No matches" never flashes before the first answer.
    val results by produceState<List<Document>?>(emptyList(), query) {
        if (trimmed.isEmpty() || slashMode) {
            value = emptyList()
        } else {
            value = null
            delay(DEBOUNCE_MILLIS)
            value = search(trimmed)
        }
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = true,
        onBackCompleted = onDismiss,
    )
    Surface(Modifier.fillMaxSize().testTag(SkeinSearchTestTags.OVERLAY)) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = SkeinSize.paletteMaxWidth).fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(SkeinSpacing.space8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            painterResource(SkeinIcons.Close),
                            contentDescription = "Close search",
                            modifier = Modifier.size(SkeinSize.iconStandard),
                        )
                    }
                    SecureTextField(
                        value = queryValue,
                        onValueChange = { queryValue = it },
                        singleLine = true,
                        imeAction = ImeAction.Search,
                        keyboardActions =
                            KeyboardActions(
                                onSearch = {
                                    if (slashMode) {
                                        matchedCommands.firstOrNull()?.let { cmd ->
                                            onDismiss()
                                            cmd.onRun()
                                        }
                                    } else {
                                        val firstDoc = results?.firstOrNull()
                                        if (firstDoc != null) {
                                            onOpen(firstDoc)
                                        } else {
                                            matchedCommands.firstOrNull()?.let { cmd ->
                                                onDismiss()
                                                cmd.onRun()
                                            }
                                        }
                                    }
                                },
                            ),
                        placeholder = {
                            Text(
                                if (commands.isEmpty()) {
                                    "Search notes, files and chats"
                                } else {
                                    "Search notes, chats, or type / for commands"
                                },
                            )
                        },
                        modifier =
                            Modifier
                                .weight(1f)
                                .focusRequester(focus)
                                .testTag(SkeinSearchTestTags.FIELD),
                    )
                }
                val found = results
                val hasDocumentQuery = trimmed.isNotEmpty() && !slashMode
                val noMatches =
                    when {
                        slashMode -> matchedCommands.isEmpty()
                        hasDocumentQuery && found != null -> found.isEmpty() && matchedCommands.isEmpty()
                        else -> false
                    }
                if (noMatches) {
                    Text(
                        if (slashMode) "No matching commands" else "No matches",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(SkeinSpacing.space16).testTag(SkeinSearchTestTags.NO_MATCHES),
                    )
                }
                val docs = found.orEmpty()
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth().testTag(SkeinSearchTestTags.RESULTS),
                    contentPadding = PaddingValues(bottom = entryBottomObstruction()),
                ) {
                    if (matchedCommands.isNotEmpty()) {
                        item(key = "section-commands") { SkeinSectionHeader("Commands") }
                        items(matchedCommands, key = { "cmd:${it.id}" }) { cmd ->
                            SkeinListRow(
                                title = "${cmd.slash}  ${cmd.title}",
                                supportingText = cmd.description,
                                leadingIcon = cmd.icon,
                                onClick = {
                                    onDismiss()
                                    cmd.onRun()
                                },
                                modifier = Modifier.testTag(SkeinSearchTestTags.commandRow(cmd.id)),
                            )
                        }
                    }
                    if (docs.isNotEmpty()) {
                        if (commands.isNotEmpty()) {
                            item(key = "section-documents") { SkeinSectionHeader("Notes & chats") }
                        }
                        items(docs, key = { it.id }) { document ->
                            SkeinListRow(
                                title = document.title.ifBlank { "Untitled" },
                                supportingText = document.kind.label,
                                leadingIcon = document.kind.icon,
                                onClick = { onOpen(document) },
                            )
                        }
                    }
                }
            }
        }
    }
}

private val DocumentKind.label: String
    get() =
        when (this) {
            DocumentKind.CHAT -> "Chat"
            DocumentKind.NOTE -> "Note"
            DocumentKind.ATTACHMENT -> "File"
            DocumentKind.AIOUT -> "AI output"
        }

private val DocumentKind.icon: Int
    get() =
        when (this) {
            DocumentKind.CHAT -> SkeinIcons.Chat
            DocumentKind.NOTE -> SkeinIcons.Note
            DocumentKind.ATTACHMENT -> SkeinIcons.File
            DocumentKind.AIOUT -> SkeinIcons.AiOutput
        }

/** The command bar's debounce. */
private const val DEBOUNCE_MILLIS = 150L
