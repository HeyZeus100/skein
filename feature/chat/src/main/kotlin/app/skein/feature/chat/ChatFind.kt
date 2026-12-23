package app.skein.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.feature.shell.input.SecureTextField

public const val CHAT_FIND_BAR_TEST_TAG: String = "app.skein.feature.chat.FindBar"
public const val CHAT_FIND_FIELD_TEST_TAG: String = "app.skein.feature.chat.FindField"
public const val CHAT_FIND_COUNT_TEST_TAG: String = "app.skein.feature.chat.FindCount"
public const val CHAT_FIND_PREV_TEST_TAG: String = "app.skein.feature.chat.FindPrev"
public const val CHAT_FIND_NEXT_TEST_TAG: String = "app.skein.feature.chat.FindNext"
public const val CHAT_FIND_CLOSE_TEST_TAG: String = "app.skein.feature.chat.FindClose"

/** One literal case-insensitive match inside a message's displayed text. */
public data class ChatFindMatch(
    val messageId: String,
    /** Zero-based occurrence index inside this message (oldest to newest within the message). */
    val occurrenceInMessage: Int,
    val startOffset: Int,
    val endOffset: Int,
)

/**
 * Finds all non-overlapping case-insensitive matches of [query] across [messages]
 * in chronological order (oldest message first, left-to-right inside each message).
 */
public fun findChatMatches(
    messages: List<ChatMessageUi>,
    query: String,
): List<ChatFindMatch> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    val matches = mutableListOf<ChatFindMatch>()
    for (message in messages) {
        val text = message.displayText
        var occurrence = 0
        var searchFrom = 0
        while (searchFrom <= text.length - needle.length) {
            val found = text.indexOf(needle, startIndex = searchFrom, ignoreCase = true)
            if (found < 0) break
            matches +=
                ChatFindMatch(
                    messageId = message.id,
                    occurrenceInMessage = occurrence,
                    startOffset = found,
                    endOffset = found + needle.length,
                )
            occurrence++
            searchFrom = found + needle.length
        }
    }
    return matches
}

/**
 * Overlays search-match background highlights onto [source] without disturbing
 * existing Markdown spans or inline citation annotations.
 */
internal fun highlightSearchText(
    source: AnnotatedString,
    query: String,
    highlightColor: Color,
    activeColor: Color,
    activeTextColor: Color,
    activeOccurrence: Int? = null,
): AnnotatedString {
    val needle = query.trim()
    if (needle.isEmpty() || source.isEmpty()) return source
    val haystack = source.text
    var first = haystack.indexOf(needle, startIndex = 0, ignoreCase = true)
    if (first < 0) return source
    return buildAnnotatedString {
        append(source)
        var occurrence = 0
        var pos = first
        while (pos >= 0 && pos + needle.length <= haystack.length) {
            val isActive = occurrence == activeOccurrence
            addStyle(
                style =
                    if (isActive) {
                        SpanStyle(background = activeColor, color = activeTextColor)
                    } else {
                        SpanStyle(background = highlightColor)
                    },
                start = pos,
                end = pos + needle.length,
            )
            occurrence++
            pos = haystack.indexOf(needle, startIndex = pos + needle.length, ignoreCase = true)
        }
    }
}

/**
 * T3 Code-style in-thread Find bar: sits flat beneath the chat top bar, keeps
 * its query in composition state only (never saved to Bundles or logs), and
 * closes cleanly on Back.
 */
@Composable
internal fun ChatFindBar(
    query: String,
    onQueryChange: (String) -> Unit,
    matchCount: Int,
    activeIndex: Int,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = true,
        onBackCompleted = onClose,
    )
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .testTag(CHAT_FIND_BAR_TEST_TAG),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SkeinSpacing.space8, vertical = SkeinSpacing.space4),
        ) {
            SecureTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                imeAction = ImeAction.Search,
                keyboardActions = KeyboardActions(onSearch = { if (matchCount > 0) onNext() }),
                placeholder = { Text("Find in chat") },
                modifier =
                    Modifier
                        .weight(1f)
                        .focusRequester(focus)
                        .testTag(CHAT_FIND_FIELD_TEST_TAG),
            )
            if (query.isNotBlank()) {
                val label = if (matchCount == 0) "0 / 0" else "${activeIndex + 1} / $matchCount"
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier =
                        Modifier
                            .padding(horizontal = SkeinSpacing.space8)
                            .testTag(CHAT_FIND_COUNT_TEST_TAG),
                )
            }
            IconButton(
                onClick = onPrevious,
                enabled = matchCount > 0,
                modifier = Modifier.testTag(CHAT_FIND_PREV_TEST_TAG),
            ) {
                Icon(
                    painter = painterResource(SkeinIcons.Send),
                    contentDescription = "Previous match",
                    modifier = Modifier.size(SkeinSize.iconStandard),
                )
            }
            IconButton(
                onClick = onNext,
                enabled = matchCount > 0,
                modifier = Modifier.testTag(CHAT_FIND_NEXT_TEST_TAG),
            ) {
                Icon(
                    painter = painterResource(SkeinIcons.JumpToLatest),
                    contentDescription = "Next match",
                    modifier = Modifier.size(SkeinSize.iconStandard),
                )
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.testTag(CHAT_FIND_CLOSE_TEST_TAG),
            ) {
                Icon(
                    painter = painterResource(SkeinIcons.Close),
                    contentDescription = "Close find",
                    modifier = Modifier.size(SkeinSize.iconStandard),
                )
            }
        }
        HorizontalDivider(thickness = SkeinSize.hairline, color = MaterialTheme.colorScheme.outlineVariant)
    }
}
