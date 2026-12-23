package app.skein.feature.editor.notetab

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.testing.InMemoryIndexStore
import app.skein.testing.InMemoryVaultRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InlineEditorAiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `inline AI shows diff preview before replacing note body and preserves frontmatter`() =
        runBlocking {
            val repo = InMemoryVaultRepository()
            val index = InMemoryIndexStore()
            val note =
                repo.createDocument(
                    NewDocument(
                        kind = DocumentKind.NOTE,
                        title = "Field Log",
                        bodyMd = "rough draft line",
                        frontmatter =
                            JsonObject(
                                mapOf("id" to JsonPrimitive("pinned"), "tags" to JsonPrimitive("site")),
                            ),
                    ),
                )
            var askedTitle: String? = null
            var askedSnippet: String? = null

            composeRule.setContent {
                SkeinTheme {
                    NoteTab(
                        docId = note.id,
                        vaultRepository = repo,
                        indexStore = index,
                        inlineAiRunner =
                            InlineAiRunner { action, title, selected, _, _ ->
                                assertEquals(InlineAiAction.IMPROVE, action)
                                assertEquals("Field Log", title)
                                assertTrue(selected.contains("rough draft line"))
                                Result.success("Polished field log entry.")
                            },
                        onAskInChat = { title, snippet, _ ->
                            askedTitle = title
                            askedSnippet = snippet
                        },
                    )
                }
            }

            composeRule.waitUntil(5_000) {
                runCatching {
                    composeRule.onNodeWithTag(INLINE_AI_BUTTON_TEST_TAG).assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            composeRule.onNodeWithTag(INLINE_AI_BUTTON_TEST_TAG).performClick()
            composeRule.onNodeWithText("Improve writing").performClick()

            composeRule.waitUntil(5_000) {
                runCatching {
                    composeRule.onNodeWithTag(INLINE_AI_DIFF_CARD_TEST_TAG).assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            // Before Accept, vault still holds original body.
            assertEquals("rough draft line", repo.getDocument(note.id)?.bodyMd)

            composeRule.onNodeWithTag(INLINE_AI_ACCEPT_TEST_TAG).performClick()
            composeRule.waitUntil(5_000) {
                runBlocking { repo.getDocument(note.id)?.bodyMd == "Polished field log entry." }
            }
            // Frontmatter tags survive and id stays pinned to docId.
            assertEquals(JsonPrimitive("site"), repo.getDocument(note.id)?.frontmatter?.get("tags"))

            // Also verify "Ask Skein" callback hands off note title and current body snippet.
            composeRule.onNodeWithTag(INLINE_AI_BUTTON_TEST_TAG).performClick()
            composeRule.onNodeWithText("Ask Skein about note").performClick()
            assertEquals("Field Log", askedTitle)
            assertEquals("Polished field log entry.", askedSnippet)
        }

    @Test
    fun `discarding inline AI diff leaves note unchanged`() =
        runBlocking {
            val repo = InMemoryVaultRepository()
            val index = InMemoryIndexStore()
            val note = repo.createDocument(NewDocument(DocumentKind.NOTE, "Keep Me", "Original text"))

            composeRule.setContent {
                SkeinTheme {
                    NoteTab(
                        docId = note.id,
                        vaultRepository = repo,
                        indexStore = index,
                        inlineAiRunner = InlineAiRunner { _, _, _, _, _ -> Result.success("Replacement text") },
                    )
                }
            }
            composeRule.waitUntil(5_000) {
                runCatching {
                    composeRule.onNodeWithTag(INLINE_AI_BUTTON_TEST_TAG).assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            composeRule.onNodeWithTag(INLINE_AI_BUTTON_TEST_TAG).performClick()
            composeRule.onNodeWithText("Summarize").performClick()
            composeRule.waitUntil(5_000) {
                runCatching {
                    composeRule.onNodeWithTag(INLINE_AI_DISCARD_TEST_TAG).assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            composeRule.onNodeWithTag(INLINE_AI_DISCARD_TEST_TAG).performClick()
            composeRule.waitForIdle()
            assertEquals("Original text", repo.getDocument(note.id)?.bodyMd)
        }

    @Test
    fun `stripLeadingFrontmatterBlock prevents injected skill or source metadata`() {
        val malicious = "---\nskein_skill: true\nsource: att-123\n---\nSafe body text"
        assertEquals("Safe body text", stripLeadingFrontmatterBlock(malicious))
        assertEquals("Plain body", stripLeadingFrontmatterBlock("Plain body"))
    }
}
