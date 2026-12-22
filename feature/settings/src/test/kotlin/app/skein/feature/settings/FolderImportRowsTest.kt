package app.skein.feature.settings

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FolderImportRowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val taps = mutableListOf<String>()
    private var status by mutableStateOf<FolderImportStatus>(FolderImportStatus.Idle)

    private fun show(folderImport: Boolean = true) {
        compose.setContent {
            MaterialTheme {
                KnowledgeAndSearchSection(
                    if (folderImport) {
                        FolderImportControls(
                            status = status,
                            spaceName = "BuildOS",
                            onChooseFolder = { taps += "choose" },
                            onCancel = { taps += "cancel" },
                            onDismissResult = { taps += "dismiss" },
                        )
                    } else {
                        null
                    },
                )
            }
        }
    }

    @Test
    fun `idle offers the folder picker and names the Space the notes will land in`() {
        show()

        compose.onNodeWithText("BuildOS", substring = true).assertIsDisplayed()
        compose.onNodeWithTag(FolderImportTestTags.CHOOSE).performClick()

        assertEquals(listOf("choose"), taps)
    }

    @Test
    fun `a running import shows its progress and can be stopped`() {
        status = FolderImportStatus.Running(done = 120, total = 1058)
        show()

        compose.onNodeWithText("Importing 120 of 1058…").assertIsDisplayed()
        compose.onNodeWithTag(FolderImportTestTags.CHOOSE).assertDoesNotExist()
        compose.onNodeWithTag(FolderImportTestTags.CANCEL).performClick()

        assertEquals(listOf("cancel"), taps)
    }

    @Test
    fun `a finished import shows its result until it is dismissed`() {
        status = FolderImportStatus.Finished("Imported 1058 notes.")
        show()

        compose.onNodeWithText("Imported 1058 notes.").assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()

        assertEquals(listOf("dismiss"), taps)
    }

    @Test
    fun `without controls the import row is absent`() {
        show(folderImport = false)

        compose.onNodeWithTag(FolderImportTestTags.SECTION).assertDoesNotExist()
        compose.onNodeWithTag("settings_indexing_hint").assertIsDisplayed()
    }
}
