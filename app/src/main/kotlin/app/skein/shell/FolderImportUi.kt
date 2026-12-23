// skein-u838 — connects Settings' "Import a folder…" row to the process-scoped
// `FolderImportJob` (skein-a0mm). The system folder picker returns a tree URI;
// the job reads it and imports every Markdown/text file into a Space named
// after the folder, created here if it does not exist yet, so an imported
// collection never mixes with the notes already in the vault. Choosing the
// same folder again continues into the same Space.

package app.skein.shell

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.skein.SkeinApplication
import app.skein.core.model.PersonaId
import app.skein.core.model.PersonaService
import app.skein.feature.settings.FolderImportControls
import app.skein.feature.settings.FolderImportStatus
import app.skein.transfer.FolderImportOutcome
import app.skein.transfer.FolderImportState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** `null` when this process has no [SkeinApplication] (a preview), which hides the row. */
@Composable
internal fun rememberFolderImportControls(personas: PersonaService): FolderImportControls? {
    val app = LocalContext.current.applicationContext as? SkeinApplication ?: return null
    val scope = rememberCoroutineScope()
    val job = remember(app) { app.vault.folderImport }
    val state by job.state.collectAsState()
    var dismissed by remember { mutableStateOf<FolderImportState?>(null) }
    var refused by remember { mutableStateOf(false) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                dismissed = null
                scope.launch {
                    refused =
                        try {
                            val space = spaceForFolder(personas, folderName(app.contentResolver, uri))
                            !job.start(uri, space)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            true
                        }
                }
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

/** The Space for an imported folder: the one already carrying its name, else a new one. */
internal suspend fun spaceForFolder(
    personas: PersonaService,
    folderName: String?,
): PersonaId {
    val name =
        folderName
            ?.replace(LINE_BREAKS, " ")
            ?.trim()
            ?.take(MAX_SPACE_NAME)
            ?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: DEFAULT_SPACE_NAME
    val existing = personas.observeAll().first().firstOrNull { it.name == name }
    return (existing ?: personas.create(name = name, systemPrompt = null, defaultModel = null)).id
}

/** The picked folder's own name, or null when the provider will not say. */
internal fun folderName(
    resolver: ContentResolver,
    treeUri: Uri,
): String? =
    try {
        val folder = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        resolver.query(folder, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { rows ->
            if (rows.moveToFirst()) rows.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

private const val DEFAULT_SPACE_NAME = "Imported folder"
private const val MAX_SPACE_NAME = 60
private val LINE_BREAKS = Regex("[\\r\\n\\t]+")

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
