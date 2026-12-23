package app.skein.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.DocId
import app.skein.core.model.DocumentKind
import app.skein.core.model.Locator
import app.skein.core.model.PersonaId
import app.skein.core.model.RecallSource
import app.skein.core.model.Retrieved
import app.skein.core.model.Role
import app.skein.core.model.TimelineFilter
import app.skein.core.model.VaultRepository
import kotlinx.coroutines.flow.first

public const val THREAD_REF_POPUP_TEST_TAG: String = "app.skein.feature.chat.ThreadRefPopup"

public fun threadRefRowTestTag(index: Int): String = "$THREAD_REF_POPUP_TEST_TAG.row.$index"

/** One chat suggestion offered when the user types `@` in the composer. */
public data class ThreadRefSuggestion(
    val id: DocId,
    val title: String,
    val isSideChat: Boolean = false,
)

/** An active `@query` trigger immediately before the caret. */
public data class ThreadRefTrigger(
    val start: Int,
    val query: String,
)

private val THREAD_REF_TOKEN_REGEX = Regex("@\\[([^\\]\\n]{1,200})]")

/**
 * Detects an active `@` thread-mention trigger right before the caret.
 * Must appear at start-of-string or after whitespace (so emails like `a@b.com` do not trigger),
 * must not contain a newline, and closes if a bracketed reference `@[Title]` is already closed.
 */
public fun findThreadRefTrigger(textBeforeCursor: String): ThreadRefTrigger? {
    val at = textBeforeCursor.lastIndexOf('@')
    if (at < 0) return null
    if (at > 0 && !textBeforeCursor[at - 1].isWhitespace()) return null
    val partial = textBeforeCursor.substring(at + 1)
    if (partial.contains('\n') || partial.contains(']')) return null
    val query = partial.removePrefix("[")
    if (partial.startsWith(' ')) return null
    return ThreadRefTrigger(start = at, query = query)
}

/** Extracts all `@[Chat Title]` references present in [text] (deduplicated, preserving order). */
public fun extractThreadReferences(text: String): List<String> =
    THREAD_REF_TOKEN_REGEX
        .findAll(text)
        .map { it.groupValues[1].trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .toList()

/** Formats a selected thread suggestion as the inline chip token inserted into the composer. */
public fun formatThreadReference(title: String): String {
    val safe =
        title
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace("]", "")
            .trim()
            .take(200)
            .ifEmpty { "Chat" }
    return "@[$safe] "
}

/**
 * Resolves `@[Chat Title]` references inside a user message into bounded [Retrieved] passages
 * drawn from the referenced encrypted chat transcripts in [repository], scoped strictly to
 * [spaceId], excluding archived chats and [selfChatId], and preferring the newest match.
 */
internal suspend fun resolveThreadReferencePassages(
    repository: VaultRepository,
    selfChatId: DocId,
    spaceId: PersonaId?,
    userText: String,
): List<Retrieved> {
    val titles = extractThreadReferences(userText)
    if (titles.isEmpty()) return emptyList()
    val allChats =
        repository
            .observeTimeline(
                TimelineFilter(personaId = spaceId, kinds = setOf(DocumentKind.CHAT)),
                limit = 200,
            ).first()
    val eligible =
        allChats.filter {
            it.id != selfChatId &&
                it.personaId == spaceId &&
                !ChatThreadMetadata.isArchived(it)
        }
    val resolved = mutableListOf<Retrieved>()
    var syntheticChunkId = -1L
    for (title in titles.take(MAX_REFERENCED_THREADS)) {
        val needle = title.lowercase()
        // observeTimeline returns newest-first; firstOrNull prefers the most recent chat on duplicate titles.
        val target = eligible.firstOrNull { it.title.trim().lowercase() == needle } ?: continue
        val messages = repository.listMessages(target.id).takeLast(MAX_MESSAGES_PER_THREAD_REF)
        if (messages.isEmpty()) continue
        val snippet =
            messages
                .joinToString("\n") { msg ->
                    val speaker = if (msg.role == Role.USER) "User" else "Assistant"
                    "$speaker: ${stripInterruptedMarker(msg.contentMd).trim()}"
                }.take(MAX_CHARS_PER_THREAD_REF)
        if (snippet.isBlank()) continue
        resolved +=
            Retrieved(
                chunkId = syntheticChunkId--,
                docId = target.id,
                docTitle = target.title.ifBlank { "Referenced chat" },
                text = snippet,
                score = 1.0,
                sourceKind = DocumentKind.CHAT,
                recalledBy = setOf(RecallSource.LEXICAL),
                revisionHash = target.contentHash ?: "",
                locator = Locator(0, snippet.toByteArray(Charsets.UTF_8).size),
            )
    }
    return resolved
}

/** Compact inline suggestion panel rendered above the composer input when `@` is active. */
@Composable
internal fun ThreadRefSuggestionsBar(
    suggestions: List<ThreadRefSuggestion>,
    onSelect: (ThreadRefSuggestion) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (suggestions.isEmpty()) return
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = SkeinSpacing.space8, vertical = SkeinSpacing.space4)
                .heightIn(max = 180.dp)
                .testTag(THREAD_REF_POPUP_TEST_TAG),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(SkeinSize.hairline, MaterialTheme.colorScheme.outlineVariant),
        shape = MaterialTheme.shapes.small,
        tonalElevation = 0.dp,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            suggestions.forEachIndexed { index, item ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag(threadRefRowTestTag(index))
                            .clickable { onSelect(item) }
                            .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
                ) {
                    Icon(
                        painter = painterResource(SkeinIcons.Chat),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(SkeinSize.iconChip),
                    )
                    Text(
                        text = if (item.isSideChat) "${item.title} (side chat)" else item.title,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = SkeinSpacing.space8).weight(1f),
                    )
                }
            }
        }
    }
}

private const val MAX_REFERENCED_THREADS = 3
private const val MAX_MESSAGES_PER_THREAD_REF = 6
private const val MAX_CHARS_PER_THREAD_REF = 1_800
