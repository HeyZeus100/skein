// skein-6as (E6.I8). Bottom bar (spec §8.4): `$` prompt glyph,
// `SecureBasicTextField` reply, `[[` wikilink autocomplete (E7.I5, shared),
// `/` command palette (an injected callback — see [onSlashCommand]'s doc:
// the palette itself lives in `:feature:shell`'s `CommandRegistry`, out of
// this bead's reach per the hard boundary), attach (SAF `OpenDocument` ->
// `ImportService` -> `[[attachment title]]`), send.
//
// skein-xtov.23.6 (DS6, docs/ux/DESIGN_SYSTEM.md §9.3): attach/send/stop
// were the colour-emoji/Unicode glyphs 📎/⏎/■ — this composer survives
// Wave 3, so it's swapped to `SkeinIcons` (Material Symbols `add`/
// `arrow_upward`/`stop`) here. The `$` prompt glyph is `LocalSkeinTokens`
// (a `:feature:shell` theme token DS2/DS4 are editing concurrently) and
// stays out of this bead's scope.
//
// Uses `SecureBasicTextField` (not the String-only `SecureTextField`) —
// both live in `:feature:shell`'s `input` package and both are on
// `RawTextFieldTest`'s allowlist; this bar needs the `TextFieldValue`
// overload specifically for caret position, which `[[` trigger detection
// (`AutocompleteHost.textBeforeCursor`) depends on. `SecureBasicTextField`'s
// own KDoc names exactly this need ("the cursor/selection carried by
// TextFieldValue — the Material 3 String overload does not expose that").
package app.skein.feature.chat

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.feature.chat.drafts.DraftComposerState
import app.skein.feature.editor.autocomplete.AutocompleteHost
import app.skein.feature.editor.autocomplete.Suggestion
import app.skein.feature.editor.autocomplete.WikilinkAutocompletePopup
import app.skein.feature.editor.autocomplete.rememberWikilinkAutocompleteState
import app.skein.feature.editor.autocomplete.wikilinkAutocompleteKeyEvents
import app.skein.feature.shell.input.SecureBasicTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.InputStream

public const val COMPOSER_TEST_TAG: String = "app.skein.feature.chat.Composer"

/** The whole composer card: the text field plus its controls row. */
public const val COMPOSER_CARD_TEST_TAG: String = "app.skein.feature.chat.ComposerCard"
public const val ATTACH_BUTTON_TEST_TAG: String = "app.skein.feature.chat.AttachButton"
public const val SEND_BUTTON_TEST_TAG: String = "app.skein.feature.chat.SendButton"
public const val QUEUE_BUTTON_TEST_TAG: String = "app.skein.feature.chat.QueueButton"
public const val CANCEL_BUTTON_TEST_TAG: String = "app.skein.feature.chat.CancelButton"
public const val QUEUED_FOLLOWUP_TEST_TAG: String = "app.skein.feature.chat.QueuedFollowUp"

/**
 * @param onSlashCommand fired when the composer's entire content becomes
 *   `"/"` (its first character). The bead allows an injected callback here
 *   in place of a direct `CommandRegistry` call: `:feature:shell`'s command
 *   palette API scoped to a single surface is not reachable from this
 *   module (hard boundary — this bead does not touch `:feature:shell`
 *   internals beyond `SecureBasicTextField`/theme tokens). Noted for the
 *   wiring bead (`skein-whg8`).
 * @param maxHeight space left for the composer body after reserving transcript
 *   and chrome. One text line and accessible controls remain the minimum: a
 *   very short window plus IME can make the forty-percent transcript target
 *   impossible. Test D's real-IME measurement remains the acceptance gate.
 * @param onAttach resolves an imported attachment to the `[[title]]` text
 *   to insert — see `ChatViewModel.attach`.
 */
@Composable
public fun ChatBottomBar(
    isGenerating: Boolean,
    onSend: (String) -> Unit,
    onCancel: () -> Unit,
    wikilinkSuggest: suspend (String) -> List<Suggestion>,
    onAttach: suspend (displayName: String, mimeType: String, input: InputStream) -> String?,
    modifier: Modifier = Modifier,
    onCreateWikilink: suspend (String) -> Unit = {},
    onSlashCommand: () -> Unit = {},
    composerState: DraftComposerState? = null,
    enabled: Boolean = true,
    maxHeight: Dp = Dp.Unspecified,
    placeholder: String = "Ask anything",
    onQueueFollowUp: ((String) -> Unit)? = null,
    queuedFollowUps: List<QueuedFollowUp> = emptyList(),
    onCancelQueuedFollowUp: ((String) -> Unit)? = null,
    onSendQueuedFollowUp: ((String) -> Unit)? = null,
    threadSuggest: (suspend (String) -> List<ThreadRefSuggestion>)? = null,
    insertedText: Pair<Int, String>? = null,
    controls: @Composable RowScope.() -> Unit = {},
) {
    val window = LocalWindowInfo.current.containerDpSize
    val density = LocalDensity.current
    val keyboardShown = WindowInsets.ime.getBottom(density) > 0
    val nominalLines =
        when {
            window.height < 600.dp || (window.width < 600.dp && keyboardShown) -> 3
            window.width < 600.dp -> 6
            else -> 8
        }
    val textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface)
    val lineHeight =
        with(density) {
            if (textStyle.lineHeight.isEm) {
                textStyle.fontSize.toDp() * textStyle.lineHeight.value
            } else {
                textStyle.lineHeight
                    .toDp()
            }
        }
    val maxLines =
        if (maxHeight == Dp.Unspecified || !lineHeight.value.isFinite() || lineHeight.value <= 0) {
            nominalLines
        } else {
            ((maxHeight - COMPOSER_CARD_CHROME) / lineHeight).toInt().coerceIn(1, nominalLines)
        }
    val composerValue = remember(composerState) { ComposerValue(composerState) }
    val writable = enabled && (composerState?.enabled ?: true)
    val scope = rememberCoroutineScope()
    var lastInsertSeq by remember(composerState) { mutableStateOf(0) }
    LaunchedEffect(insertedText, writable) {
        if (!writable) return@LaunchedEffect
        val (seq, textToInsert) = insertedText ?: return@LaunchedEffect
        if (seq > lastInsertSeq && textToInsert.isNotBlank()) {
            lastInsertSeq = seq
            val existing = composerValue.value.text
            val merged = if (existing.isBlank()) textToInsert else "$existing\n\n$textToInsert"
            composerValue.value = TextFieldValue(merged, selection = TextRange(merged.length))
        }
    }
    var threadSuggestions by remember { mutableStateOf<List<ThreadRefSuggestion>>(emptyList()) }
    var activeThreadTrigger by remember { mutableStateOf<ThreadRefTrigger?>(null) }
    val currentBeforeCursor =
        composerValue.value.text.substring(
            0,
            composerValue.value.selection.end
                .coerceIn(0, composerValue.value.text.length),
        )
    LaunchedEffect(currentBeforeCursor, threadSuggest) {
        val suggest = threadSuggest
        if (suggest == null) {
            activeThreadTrigger = null
            threadSuggestions = emptyList()
            return@LaunchedEffect
        }
        val trigger = findThreadRefTrigger(currentBeforeCursor)
        activeThreadTrigger = trigger
        threadSuggestions =
            if (trigger == null) {
                emptyList()
            } else {
                runCatching { suggest(trigger.query) }.getOrDefault(emptyList())
            }
    }

    val host =
        remember(composerState) {
            object : AutocompleteHost {
                override val textBeforeCursor: String
                    get() =
                        composerValue.value.text.substring(
                            0,
                            composerValue.value.selection.end
                                .coerceIn(0, composerValue.value.text.length),
                        )

                override fun replaceRange(
                    start: Int,
                    end: Int,
                    with: String,
                ) {
                    val text = composerValue.value.text
                    val newText = text.substring(0, start) + with + text.substring(end)
                    composerValue.value = TextFieldValue(text = newText, selection = TextRange(start + with.length))
                }
            }
        }
    val autocompleteState =
        rememberWikilinkAutocompleteState(host = host, suggest = wikilinkSuggest, onCreate = onCreateWikilink)

    fun sendCurrentText() {
        val text = composerValue.value.text
        if (text.isBlank() || !writable) return
        if (isGenerating) {
            val queue = onQueueFollowUp ?: return
            queue(text)
            composerValue.value = TextFieldValue("")
            autocompleteState.dismiss()
            return
        }
        onSend(text)
        if (composerState == null) composerValue.value = TextFieldValue("")
        autocompleteState.dismiss()
    }

    val context = LocalContext.current
    val attachLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val resolver = context.contentResolver
                val mimeType = resolver.getType(uri) ?: DEFAULT_MIME_TYPE
                val displayName = queryDisplayName(resolver, uri) ?: uri.lastPathSegment ?: DEFAULT_ATTACHMENT_NAME
                // UX-P0-12: an import failure (images are not supported yet and
                // throw) is reported, never an uncaught crash.
                try {
                    resolver.openInputStream(uri)?.use { input ->
                        val inserted = onAttach(displayName, mimeType, input)
                        if (inserted != null) {
                            val separator =
                                if (composerValue.value.text.isEmpty() ||
                                    composerValue.value.text.endsWith(" ")
                                ) {
                                    ""
                                } else {
                                    " "
                                }
                            val newText = composerValue.value.text + separator + inserted
                            composerValue.value = TextFieldValue(text = newText, selection = TextRange(newText.length))
                            Toast.makeText(context, "Added “$displayName” to Knowledge.", Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message =
                        if (e is UnsupportedOperationException) {
                            "Skein can't import images yet. Import a text file or PDF."
                        } else {
                            "Couldn't import “$displayName”."
                        }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
            }
        }

    // One card, T3 Code style: the text on top, its controls in a row underneath, all inside one border.
    val cardShape = MaterialTheme.shapes.medium
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8)
                .testTag(COMPOSER_CARD_TEST_TAG)
                .clip(cardShape)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(SkeinSize.hairline, MaterialTheme.colorScheme.outlineVariant, cardShape)
                .padding(top = SkeinSpacing.space12, bottom = SkeinSpacing.space4),
    ) {
        WikilinkAutocompletePopup(state = autocompleteState)
        val trigger = activeThreadTrigger
        if (threadSuggestions.isNotEmpty() && trigger != null) {
            ThreadRefSuggestionsBar(
                suggestions = threadSuggestions,
                onSelect = { suggestion ->
                    val text = composerValue.value.text
                    if (trigger.start !in 0..text.length) {
                        activeThreadTrigger = null
                        threadSuggestions = emptyList()
                        return@ThreadRefSuggestionsBar
                    }
                    val caret =
                        composerValue.value.selection.end
                            .coerceIn(trigger.start, text.length)
                    val token = formatThreadReference(suggestion.title)
                    val updated = text.substring(0, trigger.start) + token + text.substring(caret)
                    composerValue.value =
                        TextFieldValue(
                            text = updated,
                            selection = TextRange(trigger.start + token.length),
                        )
                    activeThreadTrigger = null
                    threadSuggestions = emptyList()
                },
            )
        }
        if (queuedFollowUps.isNotEmpty()) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(bottom = SkeinSpacing.space8)
                        .testTag(QUEUED_FOLLOWUP_TEST_TAG),
            ) {
                queuedFollowUps.forEach { queued ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space4),
                    ) {
                        Text(
                            text = "Queued",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = queued.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (!isGenerating && onSendQueuedFollowUp != null) {
                            IconButton(
                                onClick = { onSendQueuedFollowUp(queued.id) },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    painter = painterResource(SkeinIcons.Send),
                                    contentDescription = "Send queued message",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        if (onCancelQueuedFollowUp != null) {
                            IconButton(
                                onClick = { onCancelQueuedFollowUp(queued.id) },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    painter = painterResource(SkeinIcons.Close),
                                    contentDescription = "Remove queued message",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(
                    thickness = SkeinSize.hairline,
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
            }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = SkeinSpacing.space12)) {
            if (composerValue.value.text.isEmpty()) {
                Text(
                    text = placeholder,
                    style = textStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            SecureBasicTextField(
                value = composerValue.value,
                enabled = writable,
                onValueChange = { newValue ->
                    // Enter sends (Fold smoke #2: the soft keyboard's Enter put a
                    // newline in a multi-line field and the owner had to find the
                    // send button). A soft keyboard commits "\n" as text, so a single
                    // trailing newline typed at the end is the send gesture;
                    // Shift+Enter on a hardware keyboard inserts the newline via
                    // the key handler below. The `[[` popup keeps Enter for itself.
                    val typedNewline =
                        !autocompleteState.isVisible &&
                            newValue.text.length == composerValue.value.text.length + 1 &&
                            newValue.text.endsWith("\n") &&
                            newValue.selection.end == newValue.text.length
                    if (typedNewline) {
                        if (composerValue.value.text.isNotBlank()) sendCurrentText()
                    } else {
                        val wasEmpty = composerValue.value.text.isEmpty()
                        if (wasEmpty && newValue.text == "/") {
                            composerValue.value = TextFieldValue("")
                            autocompleteState.dismiss()
                            onSlashCommand()
                        } else {
                            composerValue.value = newValue
                            autocompleteState.onTextChanged()
                        }
                    }
                },
                textStyle = textStyle,
                maxLines = maxLines,
                imeAction = ImeAction.Send,
                keyboardActions = KeyboardActions(onSend = { sendCurrentText() }),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag(COMPOSER_TEST_TAG)
                        .wikilinkAutocompleteKeyEvents(autocompleteState)
                        .onPreviewKeyEvent { event ->
                            val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
                            if (!enter || event.type != KeyEventType.KeyDown || autocompleteState.isVisible) {
                                false
                            } else if (event.isShiftPressed) {
                                val text = composerValue.value.text
                                val start = composerValue.value.selection.start
                                val end = composerValue.value.selection.end
                                composerValue.value =
                                    TextFieldValue(
                                        text = text.substring(0, start) + "\n" + text.substring(end),
                                        selection = TextRange(start + 1),
                                    )
                                true
                            } else {
                                sendCurrentText()
                                true
                            }
                        },
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = SkeinSpacing.space4),
        ) {
            IconButton(
                onClick = { attachLauncher.launch(ATTACHABLE_MIME_TYPES) },
                enabled = writable,
                modifier = Modifier.testTag(ATTACH_BUTTON_TEST_TAG),
            ) {
                Icon(painter = painterResource(SkeinIcons.Attach), contentDescription = "Import file to Knowledge")
            }
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) { controls() }
            if (isGenerating) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space4),
                ) {
                    if (onQueueFollowUp != null && writable && composerValue.value.text.isNotBlank()) {
                        FilledTonalIconButton(
                            onClick = { sendCurrentText() },
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.testTag(QUEUE_BUTTON_TEST_TAG),
                        ) {
                            Icon(painter = painterResource(SkeinIcons.Send), contentDescription = "Queue follow-up")
                        }
                    }
                    FilledIconButton(
                        onClick = onCancel,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.testTag(CANCEL_BUTTON_TEST_TAG),
                    ) {
                        Icon(painter = painterResource(SkeinIcons.Stop), contentDescription = "Stop answer")
                    }
                }
            } else {
                FilledIconButton(
                    onClick = { sendCurrentText() },
                    enabled = writable && composerValue.value.text.isNotBlank(),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.testTag(SEND_BUTTON_TEST_TAG),
                ) {
                    Icon(painter = painterResource(SkeinIcons.Send), contentDescription = "Send")
                }
            }
        }
    }
}

private fun queryDisplayName(
    resolver: ContentResolver,
    uri: Uri,
): String? =
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
    }

/**
 * What the attach button offers (UX-P0-12): text, PDF, and the generic
 * types source files often arrive as. No `image/…` until image import
 * exists (E2.I9); a provider that ignores the filter still lands in the
 * error message above.
 */
internal val ATTACHABLE_MIME_TYPES =
    arrayOf("text/*", "application/pdf", "application/json", "application/xml", "application/octet-stream")

/** Everything in the card that is not text: outer margin (16), top inset (12), controls row (48), bottom inset (4). */
private val COMPOSER_CARD_CHROME = 80.dp
private const val DEFAULT_MIME_TYPE = "application/octet-stream"
private const val DEFAULT_ATTACHMENT_NAME = "attachment"

/** Production reads/writes the session store; the local value supports standalone previews/tests. */
private class ComposerValue(
    private val controlled: DraftComposerState?,
) {
    private var local by mutableStateOf(TextFieldValue(""))

    var value: TextFieldValue
        get() = controlled?.value ?: local
        set(value) {
            if (controlled != null) controlled.onValueChange(value) else local = value
        }
}
