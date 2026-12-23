package app.skein.feature.shell.host

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.designsystem.theme.SkeinThemeMode
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.testing.FakeClock
import app.skein.testing.InMemoryVaultRepository
import app.skein.testing.SkeinLogCaptureRule
import app.skein.testing.ui.skeinComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Search behavior retained when AL-09c retires the old CommandBarState. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SkeinSearchTest {
    @get:Rule
    val composeRule = skeinComposeRule()

    @get:Rule
    val logCapture = SkeinLogCaptureRule()

    @Test
    fun `title hits precede body-only hits and a document appears once`() =
        runBlocking {
            val clock = FakeClock()
            val repository = InMemoryVaultRepository(clock = clock::now)
            val body = repository.createDocument(NewDocument(DocumentKind.NOTE, "Body-only note", "quantum"))
            clock.advanceBy(1)
            val title = repository.createDocument(NewDocument(DocumentKind.NOTE, "Quantum notes", "unrelated"))
            clock.advanceBy(1)
            val both = repository.createDocument(NewDocument(DocumentKind.NOTE, "Quantum in both", "quantum"))

            assertEquals(listOf(both.id, title.id, body.id), vaultSearch(repository)("quantum").map { it.id })
        }

    @Test
    fun `blank search does not query and submitting opens the first result without logging contents`() {
        val repository = InMemoryVaultRepository()
        val document =
            runBlocking {
                repository.createDocument(NewDocument(DocumentKind.NOTE, "Secret project", "Confidential body"))
            }
        val queries = mutableListOf<String>()
        val opened = mutableListOf<Document>()
        composeRule.setContent {
            SkeinTheme {
                SkeinSearchOverlay(
                    search = { query ->
                        queries += query
                        vaultSearch(repository)(query)
                    },
                    onOpen = { opened += it },
                    onDismiss = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertTrue(queries.isEmpty())
        composeRule.onNodeWithTag(SkeinSearchTestTags.FIELD).performTextInput("  Secret  ")
        composeRule.waitUntil(5_000) { queries.isNotEmpty() }
        composeRule.onNodeWithText("Secret project").assertIsDisplayed()
        composeRule.onNodeWithTag(SkeinSearchTestTags.FIELD).performImeAction()
        composeRule.runOnIdle {
            assertEquals(listOf("Secret"), queries)
            assertEquals(listOf(document.id), opened.map { it.id })
            assertTrue(logCapture.captured().none { "Secret" in it.message || "Confidential" in it.message })
        }
    }

    @Test
    fun `no matches is visible and submitting does not open anything`() {
        val opened = mutableListOf<Document>()
        composeRule.setContent {
            SkeinTheme { SkeinSearchOverlay(search = { emptyList() }, onOpen = { opened += it }, onDismiss = {}) }
        }
        composeRule.onNodeWithTag(SkeinSearchTestTags.FIELD).performTextInput("nothing matches")
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(
                    androidx.compose.ui.test
                        .hasTestTag(SkeinSearchTestTags.NO_MATCHES),
                ).fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithTag(SkeinSearchTestTags.NO_MATCHES).assertIsDisplayed()
        composeRule.onNodeWithTag(SkeinSearchTestTags.FIELD).performImeAction()
        composeRule.runOnIdle { assertTrue(opened.isEmpty()) }
    }

    @Test
    fun `slash mode lists commands without querying vault and runs selected command`() {
        val queries = mutableListOf<String>()
        val ran = mutableListOf<String>()
        var dismissed = false
        val commands =
            listOf(
                SkeinCommand("new", "/new", "New chat", "Start a fresh conversation", SkeinIcons.NewChat) {
                    ran += "new"
                },
                SkeinCommand("find", "/find", "Find in chat", "Search this conversation", SkeinIcons.Search) {
                    ran += "find"
                },
            )
        composeRule.setContent {
            SkeinTheme {
                SkeinSearchOverlay(
                    search = { q ->
                        queries += q
                        emptyList()
                    },
                    onOpen = {},
                    onDismiss = { dismissed = true },
                    initialQuery = "/",
                    commands = commands,
                )
            }
        }
        composeRule.waitForIdle()
        assertTrue(queries.isEmpty())
        composeRule.onNodeWithTag(SkeinSearchTestTags.commandRow("new")).assertIsDisplayed()
        composeRule.onNodeWithTag(SkeinSearchTestTags.commandRow("find")).assertIsDisplayed()

        composeRule.onNodeWithTag(SkeinSearchTestTags.FIELD).performTextInput("fin")
        composeRule.onNodeWithTag(SkeinSearchTestTags.commandRow("new")).assertDoesNotExist()
        composeRule.onNodeWithTag(SkeinSearchTestTags.commandRow("find")).assertIsDisplayed().performClick()

        assertTrue(queries.isEmpty())
        assertTrue(dismissed)
        assertEquals(listOf("find"), ran)
    }

    @Test
    fun `filterCommands ranks exact and prefix slash matches first`() {
        val commands =
            listOf(
                SkeinCommand("notes", "/notes", "Knowledge", "Find notes", SkeinIcons.Knowledge) {},
                SkeinCommand("find", "/find", "Find in chat", "Search messages", SkeinIcons.Search) {},
                SkeinCommand("new", "/new", "New chat", "Fresh thread", SkeinIcons.NewChat) {},
            )
        assertEquals(listOf("find", "notes"), filterCommands(commands, "/fi").map { it.id })
        assertEquals(listOf("new"), filterCommands(commands, "/new").map { it.id })
        assertTrue(filterCommands(commands, "/nonexistent").isEmpty())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w412dp-h915dp-port-420dpi")
    fun `slash command palette renders commands cleanly`() {
        val commands =
            listOf(
                SkeinCommand("new", "/new", "New chat", "Start a fresh conversation", SkeinIcons.NewChat) {},
                SkeinCommand("note", "/note", "New note", "Create a note in Knowledge", SkeinIcons.NewNote) {},
                SkeinCommand(
                    "find",
                    "/find",
                    "Find in chat",
                    "Search messages in this conversation",
                    SkeinIcons.Search,
                ) {},
                SkeinCommand(
                    "knowledge",
                    "/knowledge",
                    "Toggle Knowledge",
                    "Turn Knowledge search on or off",
                    SkeinIcons.Context,
                ) {},
                SkeinCommand(
                    "pin",
                    "/pin",
                    "Pin or unpin chat",
                    "Keep this chat at the top of the sidebar",
                    SkeinIcons.Pin,
                ) {},
                SkeinCommand(
                    "archive",
                    "/archive",
                    "Archive or unarchive chat",
                    "Move this chat to or from Archived",
                    SkeinIcons.Check,
                ) {
                },
                SkeinCommand("models", "/models", "Models", "Choose or import on-device models", SkeinIcons.Model) {},
            )
        composeRule.setContent {
            SkeinTheme(mode = SkeinThemeMode.DARK) {
                SkeinSearchOverlay(
                    search = { emptyList() },
                    onOpen = {},
                    onDismiss = {},
                    initialQuery = "/",
                    commands = commands,
                )
            }
        }
        composeRule.onNodeWithTag(SkeinSearchTestTags.commandRow("find")).assertIsDisplayed()
        val dir = System.getenv("SKEIN_T3_PREVIEW_DIR")?.takeIf { it.isNotBlank() } ?: return
        val out = File(dir, "t3-slash-palette.png")
        out.parentFile?.mkdirs()
        out.outputStream().use {
            composeRule
                .onRoot()
                .captureToImage()
                .asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
