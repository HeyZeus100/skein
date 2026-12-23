// skein-tsmo — the start screen no longer lists recent items (it is an empty
// page with the composer), so tests reach a chat or a note the way a person
// now does: a chat from the sidebar, a note from Knowledge.

package app.skein

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import app.skein.feature.shell.container.SkeinNavContainerTestTags

private const val SIDEBAR_WAIT_MILLIS = 30_000L

private val inSidebar = hasAnyAncestor(hasTestTag(SkeinNavContainerTestTags.DRAWER_SHEET))

private fun ComposeTestRule.openSidebar() {
    onNodeWithContentDescription("Open navigation").performSemanticsAction(SemanticsActions.OnClick)
    waitForIdle()
}

/** Opens the navigation menu and taps the chat's row in the sidebar's chat list. */
internal fun ComposeTestRule.openChatFromSidebar(title: String) {
    val row = hasText(title) and inSidebar
    openSidebar()
    waitUntil(SIDEBAR_WAIT_MILLIS) { onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
    onNode(row).performSemanticsAction(SemanticsActions.OnClick)
}

/** Opens the navigation menu, goes to Knowledge, and taps the note there. */
internal fun ComposeTestRule.openNoteFromKnowledge(title: String) {
    openSidebar()
    onNode(hasText("Knowledge") and inSidebar).performSemanticsAction(SemanticsActions.OnClick)
    val note = hasText(title) and !inSidebar
    waitUntil(SIDEBAR_WAIT_MILLIS) { onAllNodes(note).fetchSemanticsNodes().isNotEmpty() }
    onNode(note).performSemanticsAction(SemanticsActions.OnClick)
}
