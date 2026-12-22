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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.skein.core.designsystem.components.LocalSkeinWindowActive
import app.skein.core.model.DocumentKind
import app.skein.core.model.DocumentTitles
import app.skein.core.model.NewDocument
import app.skein.field.net.MacEndpoint
import app.skein.field.net.OllamaChatClient
import app.skein.vault.VaultSession
import kotlinx.coroutines.launch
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
    val store = remember(context) { MacEndpointStore(context.applicationContext) }
    var endpoint by remember { mutableStateOf(store.load()) }
    var changingMac by remember { mutableStateOf(false) }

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
                TextButton(onClick = onClose) { Text("Close") }
            }
            val current = endpoint
            if (current == null || changingMac) {
                MacSetup(
                    current = current,
                    onSave = {
                        store.save(it)
                        endpoint = it
                        changingMac = false
                    },
                    onCancel = if (current != null) ({ changingMac = false }) else null,
                )
            } else {
                WhereItRuns(current, onChange = { changingMac = true })
                CardFlow(session, current)
            }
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
    var url by rememberSaveable { mutableStateOf(current?.baseUrl ?: "https://") }
    var model by rememberSaveable { mutableStateOf(current?.model ?: DEFAULT_MODEL) }
    var error by remember { mutableStateOf<String?>(null) }
    Text("Your Mac", style = MaterialTheme.typography.titleMedium)
    Text(
        "Extra-work notes are read by a model on your Mac. Enter the Mac's private HTTPS address. " +
            "Field sends notes only to this address.",
        style = MaterialTheme.typography.bodyMedium,
    )
    OutlinedTextField(
        value = url,
        onValueChange = {
            url = it
            error = null
        },
        label = { Text("Mac address (https://…)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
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
private fun CardFlow(
    session: VaultSession,
    endpoint: MacEndpoint,
) {
    val scope = rememberCoroutineScope()
    val controller =
        remember(session, endpoint) {
            ExtraWorkController(
                extractor = OllamaChatClient(endpoint),
                modelLabel = "${endpoint.model} on your Mac",
                saveNote = { title, body ->
                    session.repository.createDocument(
                        NewDocument(
                            kind = DocumentKind.NOTE,
                            title = DocumentTitles.normalize(title.take(DocumentTitles.MAX_LENGTH)),
                            bodyMd = body,
                        ),
                    )
                },
            )
        }
    val state by controller.state.collectAsState()
    when (val s = state) {
        is CardState.Writing ->
            Writing(s, onExtract = { scope.launch { controller.extract(it) } }) {
                scope.launch { controller.keepForLater() }
            }
        is CardState.Extracting -> {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator()
                Text("Reading the note on your Mac. This can take a minute.")
            }
        }
        is CardState.Review ->
            Review(
                state = s,
                onEdit = controller::edit,
                onApprove = { scope.launch { controller.approve() } },
                onBack = controller::backToNote,
            )
        is CardState.Saved -> {
            Text(
                if (s.extracted) "Saved to your notes as “${s.title}”." else "Note kept for later as “${s.title}”.",
                style = MaterialTheme.typography.bodyLarge,
            )
            Button(onClick = controller::startOver) { Text("New record") }
        }
    }
}

@Composable
private fun Writing(
    state: CardState.Writing,
    onExtract: (String) -> Unit,
    onKeepForLater: () -> Unit,
) {
    var note by rememberSaveable(state.note) { mutableStateOf(state.note) }
    OutlinedTextField(
        value = note,
        onValueChange = { note = it },
        label = { Text("Jobsite note") },
        placeholder = { Text("Type or paste what was said: who asked, what changed, where, any price or hours.") },
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 160.dp)
                .testTag(FieldTestTags.NOTE),
    )
    state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { onExtract(note) }, modifier = Modifier.testTag(FieldTestTags.EXTRACT)) {
            Text(if (state.canKeepForLater) "Try again" else "Make the record")
        }
        // Keeps exactly the note that was sent; editing it clears this option until the next attempt.
        if (state.canKeepForLater && note == state.note) {
            OutlinedButton(onClick = onKeepForLater) { Text("Keep note for later") }
        }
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
            OutlinedTextField(
                value = field.text,
                onValueChange = { onEdit(field.name, it) },
                label = { Text(field.label) },
                isError = field.error != null,
                enabled = !state.saving,
                modifier = Modifier.fillMaxWidth(),
            )
            val caption =
                when {
                    field.error != null -> field.error
                    field.suggested == null -> "Not stated in the note."
                    !field.grounded ->
                        "The model suggested “${field.suggested}” but no matching words were found in the note. " +
                            "Type it in only if it is right."
                    else -> "From the note: “${field.quote}”"
                }
            Text(
                caption,
                style = MaterialTheme.typography.bodySmall,
                color =
                    if (field.error != null || (field.suggested != null && !field.grounded)) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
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
