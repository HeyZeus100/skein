package app.skein.feature.shell.host

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.navigation.ChatKey
import app.skein.core.navigation.Destination
import app.skein.core.navigation.NoteKey
import app.skein.core.navigation.ObjectKind
import app.skein.core.navigation.SkeinId
import app.skein.core.navigation.SkeinNavigationState
import app.skein.core.vault.session.UnlockManager
import app.skein.feature.shell.container.ChatHistoryItem
import app.skein.feature.shell.container.ChatHistoryRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkspaceOpenBesideTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val manager = UnlockManager(keyProvider = RecordingKeyProvider())

    private fun shell(owner: String) =
        SkeinShellState(SkeinNavigationState.initial(), emptyMap(), SessionEntryStores(manager), ownerKey = owner)

    @Test
    fun `openBeside enables split view and tracks active peer note without disturbing chat pane`() {
        val workspace = SkeinWorkspaceState(shell("primary"), shell("secondary"))
        val chatId = SkeinId.random()
        val noteId = SkeinId.random()

        workspace.primary.navigate { goTo(it, ChatKey(chatId)) }
        assertNull(workspace.activeNoteIdInOtherPane(WorkspacePane.PRIMARY))

        workspace.openBeside(WorkspacePane.PRIMARY, noteId.value, ObjectKind.NOTE)
        assertTrue(workspace.splitRequested)
        assertEquals(
            ChatKey(chatId),
            workspace.primary.nav.currentStack
                .last(),
        )
        assertEquals(Destination.KNOWLEDGE, workspace.secondary.nav.topLevel)
        assertEquals(
            NoteKey(noteId),
            workspace.secondary.nav.currentStack
                .last(),
        )
        assertEquals(noteId.value, workspace.activeNoteIdInOtherPane(WorkspacePane.PRIMARY))
    }

    @Test
    fun `ChatHistoryRow renders Answering and Review status badges cleanly`() {
        composeRule.setContent {
            SkeinTheme {
                androidx.compose.foundation.layout.Column {
                    ChatHistoryRow(
                        ChatHistoryItem(
                            id = "c1",
                            title = "Live run",
                            lastMessageAtMillis = 1L,
                            timeLabel = "9:41",
                            isAnswering = true,
                            needsApproval = true,
                            onOpen = {},
                        ),
                    )
                    ChatHistoryRow(
                        ChatHistoryItem(
                            id = "c2",
                            title = "Awaiting edit",
                            lastMessageAtMillis = 1L,
                            timeLabel = "9:40",
                            isAnswering = false,
                            needsApproval = true,
                            branchCount = 2,
                            onOpen = {},
                            onShowBranches = {},
                        ),
                    )
                }
            }
        }
        composeRule.onNodeWithText("Answering…").assertIsDisplayed()
        composeRule.onNodeWithText("Review").assertIsDisplayed()
    }
}
