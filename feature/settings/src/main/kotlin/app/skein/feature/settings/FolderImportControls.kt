// skein-u838 — "Import a folder…" (INFORMATION_ARCHITECTURE.md §8b). The
// import itself is `:app`'s `FolderImportJob` (skein-a0mm); this module only
// draws its state and forwards taps, so it knows nothing about files or the
// vault.

package app.skein.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinOutlinedButton
import app.skein.core.designsystem.components.SkeinTextButton

/** What the folder import is doing, in the words the screen shows. */
sealed interface FolderImportStatus {
    data object Idle : FolderImportStatus

    /** [total] is 0 while the folder is still being read. */
    data class Running(
        val done: Int,
        val total: Int,
    ) : FolderImportStatus

    data class Finished(
        val message: String,
    ) : FolderImportStatus
}

/** State and actions for the import row, supplied by the app; `null` hides the row. */
class FolderImportControls(
    val status: FolderImportStatus,
    val onChooseFolder: () -> Unit,
    val onCancel: () -> Unit,
    val onDismissResult: () -> Unit,
)

object FolderImportTestTags {
    const val SECTION = "settings_folder_import"
    const val CHOOSE = "settings_folder_import_choose"
    const val CANCEL = "settings_folder_import_cancel"
    const val STATUS = "settings_folder_import_status"
}

@Composable
fun FolderImportRows(
    controls: FolderImportControls,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(
                    horizontal = 16.dp,
                    vertical = 8.dp,
                ).testTag(FolderImportTestTags.SECTION),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Import a folder", style = MaterialTheme.typography.bodyLarge)
        Text(
            "Brings a folder of Markdown or text notes into a new Space named after the folder, so they stay " +
                "apart from your other notes. Links between the notes are kept. " +
                "Keep Skein open and unlocked until it finishes.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (val status = controls.status) {
            FolderImportStatus.Idle ->
                SkeinOutlinedButton(
                    onClick = controls.onChooseFolder,
                    modifier = Modifier.testTag(FolderImportTestTags.CHOOSE),
                ) {
                    Text("Choose folder…")
                }
            is FolderImportStatus.Running -> {
                val text =
                    if (status.total > 0) "Importing ${status.done} of ${status.total}…" else "Reading the folder…"
                Text(text, modifier = Modifier.testTag(FolderImportTestTags.STATUS))
                // Determinate only: the project allows no endless animation (NoAmbientAnimationTest).
                if (status.total > 0) {
                    LinearProgressIndicator(
                        progress = { status.done.toFloat() / status.total },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                SkeinTextButton(onClick = controls.onCancel, modifier = Modifier.testTag(FolderImportTestTags.CANCEL)) {
                    Text("Stop")
                }
            }
            is FolderImportStatus.Finished -> {
                Text(status.message, modifier = Modifier.testTag(FolderImportTestTags.STATUS))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SkeinOutlinedButton(
                        onClick = controls.onChooseFolder,
                        modifier = Modifier.testTag(FolderImportTestTags.CHOOSE),
                    ) { Text("Choose folder…") }
                    SkeinTextButton(onClick = controls.onDismissResult) { Text("OK") }
                }
            }
        }
    }
}
