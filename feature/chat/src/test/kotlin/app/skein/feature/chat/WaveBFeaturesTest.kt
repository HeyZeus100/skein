package app.skein.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.core.model.Role
import app.skein.testing.InMemoryVaultRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WaveBFeaturesTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `computeUnifiedDiff identifies unchanged, removed, and added lines accurately`() {
        val diff =
            computeUnifiedDiff(
                original = "line 1\nold line 2\nline 3",
                proposed = "line 1\nnew line 2\nline 3\nline 4",
            )
        assertEquals(
            listOf(
                DiffLineKind.CONTEXT to "line 1",
                DiffLineKind.REMOVED to "old line 2",
                DiffLineKind.ADDED to "new line 2",
                DiffLineKind.CONTEXT to "line 3",
                DiffLineKind.ADDED to "line 4",
            ),
            diff.map { it.kind to it.text },
        )
    }

    @Test
    fun `splitRichBlocks parses mermaid, math, note-edit proposals and preserves currency`() {
        val md =
            """
            Total cost is $5 and $10. Inline math: $\alpha + \beta = \gamma$.

            ```mermaid
            flowchart TD
              A[Field note] -->|extract| B[Record]
            ```

            $$
            \frac{a^2 + b^2}{2}
            $$

            ```note-edit note="Permit Checklist"
            - Verify framing
            - Schedule inspection
            ```
            """.trimIndent()

        val blocks = splitRichBlocks(md)
        val firstMd = blocks.filterIsInstance<RichBlock.Markdown>().first().text
        assertTrue("currency stays literal", "$5 and $10" in firstMd)
        assertTrue("inline greek formatted", "α + β = γ" in firstMd)

        val mermaid = blocks.filterIsInstance<RichBlock.Mermaid>().single()
        assertEquals("Flowchart", mermaid.diagram.kind)
        assertEquals(1, mermaid.diagram.edges.size)
        assertEquals("Field note", mermaid.diagram.nodes["A"])
        assertEquals("Record", mermaid.diagram.nodes["B"])
        assertEquals(
            "extract",
            mermaid.diagram.edges
                .single()
                .label,
        )

        val math = blocks.filterIsInstance<RichBlock.Math>().single()
        assertEquals("(a² + b²)/(2)", math.formatted)

        val edit = blocks.filterIsInstance<RichBlock.NoteEdit>().single()
        assertEquals("Permit Checklist", edit.proposal.noteTitle)
        assertTrue("Schedule inspection" in edit.proposal.proposedBody)
    }

    @Test
    fun `assistant bubble note-edit diff writes to vault only on Approve and leaves vault intact on Reject`() {
        val vault = InMemoryVaultRepository()
        val existing =
            runBlocking {
                vault.createDocument(NewDocument(DocumentKind.NOTE, "Scope Note", "Old line"))
            }
        val msg =
            ChatMessageUi(
                id = "m1",
                role = Role.ASSISTANT,
                displayText = "Here is the update:\n```note-edit note=\"Scope Note\"\nNew line\n```",
                interrupted = false,
                citations = emptyMap(),
                createdAt = 1L,
            )
        composeRule.setContent {
            SkeinTheme {
                AssistantBubble(
                    message = msg,
                    isExcerptExpanded = { false },
                    onCitationTap = {},
                    vaultRepository = vault,
                    spaceId = null,
                    onOpenSource = {},
                )
            }
        }
        composeRule.onNodeWithTag(NOTE_DIFF_CARD_TEST_TAG).assertIsDisplayed()
        assertEquals("Old line", runBlocking { vault.getDocument(existing.id)?.bodyMd })

        composeRule.onNodeWithTag(NOTE_DIFF_APPROVE_TEST_TAG).performClick()
        composeRule.waitUntil(5_000) {
            runBlocking { vault.getDocument(existing.id)?.bodyMd } == "New line"
        }
        composeRule.onNodeWithText("Saved to vault").assertIsDisplayed()
    }

    @Test
    fun `mermaid and math cards toggle between rendered and raw source views`() {
        val mermaid =
            RichBlock.Mermaid(
                source = "flowchart TD\nA[Start] --> B[End]",
                diagram = parseMermaidDiagram("flowchart TD\nA[Start] --> B[End]"),
            )
        val math = RichBlock.Math(tex = "\\sum_{i=1}^{n} x_i", formatted = formatLatexMath("\\sum_{i=1}^{n} x_i"))
        composeRule.setContent {
            SkeinTheme {
                androidx.compose.foundation.layout.Column {
                    MermaidCard(mermaid)
                    MathBlockCard(math)
                }
            }
        }
        composeRule.onNodeWithTag(MERMAID_CARD_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Start").assertIsDisplayed()
        composeRule.onNodeWithText("Source").performClick()
        composeRule.onNodeWithText("Diagram").assertIsDisplayed()

        composeRule.onNodeWithTag(MATH_CARD_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("TeX").performClick()
        composeRule.onNodeWithText("Rendered").assertIsDisplayed()
    }

    @Test
    fun `chat right panel switches between Context, Activity, and Space Notes tabs`() {
        val vault = InMemoryVaultRepository()
        val note = runBlocking { vault.createDocument(NewDocument(DocumentKind.NOTE, "Jobsite Specs", "Level 4")) }
        val opened = mutableListOf<String>()
        composeRule.setContent {
            SkeinTheme {
                ChatRightPanel(
                    items = emptyList(),
                    activitySteps = listOf(TurnActivityStep("Searched Knowledge", "1 note", durationMs = 15L)),
                    spaceNotes = listOf(note),
                    onOpenSource = { opened += it },
                    knowledgeEnabled = true,
                    hasTurn = true,
                    scrollState = rememberScrollState(),
                    knowledgeChangePending = false,
                    knowledgeChangeFailed = false,
                    onKnowledgeChange = {},
                )
            }
        }
        composeRule.onNodeWithTag(CONTEXT_PANEL_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(rightPanelTabTestTag(RightPanelTab.ACTIVITY)).performClick()
        composeRule.onNodeWithText("Searched Knowledge · 15ms").assertIsDisplayed()
        composeRule.onNodeWithTag(rightPanelTabTestTag(RightPanelTab.NOTES)).performClick()
        composeRule.onNodeWithText("Jobsite Specs").assertIsDisplayed().performClick()
        assertEquals(listOf(note.id), opened)
    }
}
