package app.skein.field.card

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.skein.core.designsystem.components.LocalSkeinWindowActive
import app.skein.feature.shell.input.SecureTextField
import app.skein.field.net.MacEndpoint
import app.skein.vault.VaultSession
import kotlinx.coroutines.delay
import java.net.URI

internal object FieldTestTags {
    const val OPEN = "field_extra_work_open"
    const val NOTE = "field_extra_work_note"
    const val EXTRACT = "field_extra_work_extract"
    const val APPROVE = "field_extra_work_approve"
}

/**
 * Field's entry point, drawn over the unlocked shell: one button that opens
 * the extra-work card. It only exists while the vault is unlocked, because the
 * shell it sits on only exists then.
 */
@Composable
internal fun FieldOverlay(session: VaultSession) {
    if (!LocalSkeinWindowActive.current) return
    var open by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        FilledTonalButton(
            onClick = { open = true },
            modifier =
                Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 4.dp)
                    .testTag(FieldTestTags.OPEN),
        ) {
            Text("Extra work")
        }
    }
    if (open) {
        Dialog(
            // Back closes the card without discarding: the note in progress is in the vault.
            onDismissRequest = { open = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
        ) {
            Surface(Modifier.fillMaxSize()) {
                ExtraWorkScreen(session = session, onClose = { open = false })
            }
        }
    }
}

@Composable
private fun ExtraWorkScreen(
    session: VaultSession,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val card = remember(session) { FieldCards.forSession(session, context) }
    var endpoint by remember(card) { mutableStateOf(card.endpoints.load()) }
    var changingMac by remember { mutableStateOf(false) }
    LaunchedEffect(card) { card.launch { card.controller.restoreDraft() } }
    val close = {
        card.flush()
        onClose()
    }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 640.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Extra work record", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                // Closing never discards: the note in progress stays in the vault and comes back.
                TextButton(onClick = close) { Text("Close") }
            }
            val current = endpoint
            if (current == null || changingMac) {
                MacSetup(
                    current = current,
                    onSave = {
                        card.endpoints.save(it)
                        endpoint = it
                        changingMac = false
                    },
                    onCancel = if (current != null) ({ changingMac = false }) else null,
                )
            } else {
                WhereItRuns(current, onChange = { changingMac = true })
            }
            // Always composed, and backed by the session's card, so changing the Mac never drops the note.
            if (current != null && !changingMac) CardFlow(card)
        }
    }
}

/** Always visible: which model answers, and that it is the Mac. Never changes by itself. */
@Composable
private fun WhereItRuns(
    endpoint: MacEndpoint,
    onChange: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${endpoint.model} · runs on your Mac", style = MaterialTheme.typography.titleSmall)
            Text(
                "${hostOf(endpoint)} · the note is sent there and nowhere else",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onChange) { Text("Change") }
    }
}

@Composable
private fun MacSetup(
    current: MacEndpoint?,
    onSave: (MacEndpoint) -> Unit,
    onCancel: (() -> Unit)?,
) {
    var url by remember { mutableStateOf(current?.baseUrl ?: "https://") }
    var model by remember { mutableStateOf(current?.model ?: DEFAULT_MODEL) }
    var error by remember { mutableStateOf<String?>(null) }
    Text("Your Mac", style = MaterialTheme.typography.titleMedium)
    Text(
        "Extra-work notes are read by a model on your Mac. Enter the Mac's private HTTPS address. " +
            "Field sends notes only to this address.",
        style = MaterialTheme.typography.bodyMedium,
    )
    SecureTextField(
        value = url,
        onValueChange = {
            url = it
            error = null
        },
        label = { Text("Mac address (https://…)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    SecureTextField(
        value = model,
        onValueChange = {
            model = it
            error = null
        },
        label = { Text("Model") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = {
                MacEndpoint.parse(url, model).fold(
                    onSuccess = onSave,
                    onFailure = { error = it.message ?: "That address can't be used." },
                )
            },
        ) { Text("Save") }
        onCancel?.let { OutlinedButton(onClick = it) { Text("Cancel") } }
    }
}

@Composable
private fun CardFlow(card: FieldCard) {
    val controller = card.controller
    val state by controller.state.collectAsState()
    when (val s = state) {
        is CardState.Writing ->
            Writing(
                state = s,
                onNote = card::noteChanged,
                onExtract = { card.launch { controller.extract() } },
                onKeepForLater = { card.launch { controller.keepForLater() } },
                onDiscard = { card.launch { controller.discard() } },
                onRetryOpen = { card.launch { controller.restoreDraft() } },
            )
        is CardState.Extracting -> {
            KeepScreenOn()
            // Waiting for the Mac is not idleness: keep the idle lock from firing under the request.
            LaunchedEffect(card) {
                while (true) {
                    card.touched()
                    delay(STILL_WORKING_MILLIS)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator()
                Text("Reading the note on your Mac. This can take a minute. Your note is already saved in the vault.")
            }
        }
        is CardState.Review -> {
            KeepScreenOn()
            Review(
                state = s,
                onEdit = { name, text ->
                    card.touched()
                    controller.edit(name, text)
                },
                onApprove = { card.launch { controller.approve() } },
                onBack = controller::backToNote,
            )
        }
        is CardState.Saved -> {
            Text(
                if (s.extracted) "Saved to your notes as “${s.title}”." else "Note kept for later as “${s.title}”.",
                style = MaterialTheme.typography.bodyLarge,
            )
            Button(onClick = controller::startNew) { Text("New record") }
        }
    }
}

/** A request can take a minute; a screen timeout would lock the vault and drop the answer. */
@Composable
private fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

@Composable
private fun Writing(
    state: CardState.Writing,
    onNote: (String) -> Unit,
    onExtract: () -> Unit,
    onKeepForLater: () -> Unit,
    onDiscard: () -> Unit,
    onRetryOpen: () -> Unit,
) {
    if (!state.ready) {
        Text(state.message ?: "Opening your note…")
        if (state.message != null) Button(onClick = onRetryOpen) { Text("Try again") }
        return
    }
    var confirmDiscard by remember { mutableStateOf(false) }
    // No rememberSaveable anywhere near this text: it must never enter the Activity's saved state.
    SecureTextField(
        value = state.note,
        onValueChange = onNote,
        label = { Text("Jobsite note") },
        placeholder = { Text("Type or paste what was said: who asked, what changed, where, any price or hours.") },
        minLines = 6,
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 160.dp)
                .testTag(FieldTestTags.NOTE),
    )
    state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (state.unsaved) Text("Not saved to the vault yet.", color = MaterialTheme.colorScheme.error)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onExtract, enabled = !state.saving, modifier = Modifier.testTag(FieldTestTags.EXTRACT)) {
            Text("Make the record")
        }
        if (state.note.isNotBlank()) {
            OutlinedButton(onClick = onKeepForLater, enabled = !state.saving) {
                Text(if (state.saving) "Saving…" else "Keep note for later")
            }
            TextButton(onClick = { confirmDiscard = true }, enabled = !state.saving) { Text("Discard") }
        }
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard this note?") },
            text = { Text("The note will be deleted. This can't be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDiscard = false
                        onDiscard()
                    },
                ) { Text("Discard") }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep") } },
        )
    }
}

@Composable
private fun Review(
    state: CardState.Review,
    onEdit: (String, String) -> Unit,
    onApprove: () -> Unit,
    onBack: () -> Unit,
) {
    Text(
        "Check each line against the note. This records what was said. It is not a price and not a change order.",
        style = MaterialTheme.typography.bodyMedium,
    )
    state.fields.forEach { field ->
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            SecureTextField(
                value = field.text,
                onValueChange = { onEdit(field.name, it) },
                label = { Text(field.label) },
                isError = field.error != null,
                modifier = Modifier.fillMaxWidth(),
            )
            val flagged = field.suggested != null && !field.grounded
            val caption =
                when {
                    field.error != null -> field.error
                    field.suggested == null -> "Not stated in the note."
                    flagged ->
                        "The model suggested “${field.suggested}” but the note doesn't back it up in so many words. " +
                            "Type it in only if it is right."
                    else -> "From the note: “${field.quote}”"
                }
            Text(
                caption,
                style = MaterialTheme.typography.bodySmall,
                color =
                    if (field.error != null || flagged) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
            ExtraWorkController.reading(field)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    Text("Original note", style = MaterialTheme.typography.titleSmall)
    Text(state.draft.note, style = MaterialTheme.typography.bodyMedium)
    state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onApprove, enabled = !state.saving, modifier = Modifier.testTag(FieldTestTags.APPROVE)) {
            Text(if (state.saving) "Saving…" else "Approve and save")
        }
        OutlinedButton(onClick = onBack, enabled = !state.saving) { Text("Back to note") }
    }
}

private fun hostOf(endpoint: MacEndpoint): String =
    try {
        URI(endpoint.baseUrl).host ?: endpoint.baseUrl
    } catch (_: Exception) {
        endpoint.baseUrl
    }

private const val DEFAULT_MODEL = "gemma4:26b"
private const val STILL_WORKING_MILLIS = 20_000L
