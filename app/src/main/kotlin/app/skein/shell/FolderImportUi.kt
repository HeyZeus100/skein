// skein-u838 — connects Settings' "Import a folder…" row to the process-scoped
// `FolderImportJob` (skein-a0mm). The system folder picker returns a tree URI;
// the job reads it and imports every Markdown/text file into the Space that
// was current when the folder was chosen.

package app.skein.shell

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.skein.SkeinApplication
import app.skein.core.model.PersonaId
import app.skein.feature.settings.FolderImportControls
import app.skein.feature.settings.FolderImportStatus
import app.skein.transfer.FolderImportOutcome
import app.skein.transfer.FolderImportState

/** `null` when this process has no [SkeinApplication] (a preview), which hides the row. */
@Composable
internal fun rememberFolderImportControls(
    spaceId: PersonaId?,
    spaceName: String,
): FolderImportControls? {
    val app = LocalContext.current.applicationContext as? SkeinApplication ?: return null
    val job = remember(app) { app.vault.folderImport }
    val state by job.state.collectAsState()
    var dismissed by remember { mutableStateOf<FolderImportState?>(null) }
    var refused by remember { mutableStateOf(false) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                dismissed = null
                refused = !job.start(uri, spaceId)
            }
        }
    val status =
        when {
            refused -> FolderImportStatus.Finished("Couldn't start the import. Try again while Skein is unlocked.")
            state == dismissed -> FolderImportStatus.Idle
            else -> folderImportStatus(state)
        }
    return FolderImportControls(
        status = status,
        spaceName = spaceName,
        onChooseFolder = {
            refused = false
            picker.launch(null)
        },
        onCancel = job::cancel,
        onDismissResult = {
            refused = false
            dismissed = state
        },
    )
}

internal fun folderImportStatus(state: FolderImportState): FolderImportStatus =
    when (state) {
        FolderImportState.Idle -> FolderImportStatus.Idle
        is FolderImportState.Running -> FolderImportStatus.Running(state.done, state.total)
        is FolderImportState.Finished -> {
            val counted = notes(state.imported) + if (state.skipped > 0) ", ${state.skipped} skipped" else ""
            FolderImportStatus.Finished(
                when (state.outcome) {
                    FolderImportOutcome.COMPLETED -> "Imported $counted."
                    FolderImportOutcome.INCOMPLETE ->
                        "Imported $counted. The folder was too large or too deep to read completely."
                    FolderImportOutcome.CANCELLED -> "Import stopped. Imported $counted."
                    FolderImportOutcome.LOCKED -> "Import stopped when Skein locked. Imported $counted."
                },
            )
        }
    }

private fun notes(count: Int): String = if (count == 1) "1 note" else "$count notes"
