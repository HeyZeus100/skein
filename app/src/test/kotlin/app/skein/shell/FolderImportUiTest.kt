package app.skein.shell

import app.skein.feature.settings.FolderImportStatus
import app.skein.transfer.FolderImportOutcome
import app.skein.transfer.FolderImportState
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class FolderImportUiTest {
    @Test
    fun `idle and running states pass straight through`() {
        assertThat(folderImportStatus(FolderImportState.Idle)).isEqualTo(FolderImportStatus.Idle)
        assertThat(folderImportStatus(FolderImportState.Running(done = 3, total = 10)))
            .isEqualTo(FolderImportStatus.Running(3, 10))
    }

    @Test
    fun `each way an import can end is said plainly with its counts`() {
        fun message(
            imported: Int,
            skipped: Int,
            outcome: FolderImportOutcome,
        ) = (
            folderImportStatus(
                FolderImportState.Finished(imported, skipped, outcome),
            ) as FolderImportStatus.Finished
        ).message

        assertThat(message(1058, 0, FolderImportOutcome.COMPLETED)).isEqualTo("Imported 1058 notes.")
        assertThat(message(1, 2, FolderImportOutcome.COMPLETED)).isEqualTo("Imported 1 note, 2 skipped.")
        assertThat(message(40, 0, FolderImportOutcome.INCOMPLETE)).contains("too large or too deep")
        assertThat(message(40, 0, FolderImportOutcome.CANCELLED)).isEqualTo("Import stopped. Imported 40 notes.")
        assertThat(message(40, 0, FolderImportOutcome.LOCKED)).contains("locked")
    }
}
