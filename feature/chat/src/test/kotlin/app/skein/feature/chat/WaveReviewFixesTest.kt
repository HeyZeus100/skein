package app.skein.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.core.model.NewMessage
import app.skein.core.model.Role
import app.skein.testing.InMemoryVaultRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WaveReviewFixesTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `note-edit diff stays scoped to its Space and rejects stale concurrent edits`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val spaceANote =
                vault.createDocument(
                    NewDocument(DocumentKind.NOTE, "Spec", "Space A original", personaId = "space-a"),
                )
            val spaceBNote =
                vault.createDocument(
                    NewDocument(DocumentKind.NOTE, "Spec", "Space B secret", personaId = "space-b"),
                )

            // Lookup in space-a never sees space-b; lookup in space-c sees null.
            assertEquals(spaceANote.id, findNoteInSpace(vault, "space-a", " Spec ")?.id)
            assertNull(findNoteInSpace(vault, "space-c", "Spec"))

            // Concurrent edit to space-a causes checkBaseline=true to refuse clobbering.
            vault.replaceBody(spaceANote.id, "Space A edited concurrently")
            try {
                applyProposedNoteEdit(
                    repository = vault,
                    spaceId = "space-a",
                    proposal = ProposedNoteEdit(" Spec ", "Model proposal"),
                    expectedDocId = spaceANote.id,
                    expectedOriginalBody = "Space A original",
                    checkBaseline = true,
                )
                fail("Expected NoteEditConflictException")
            } catch (_: NoteEditConflictException) {
                // Expected.
            }
            assertEquals("Space A edited concurrently", vault.getDocument(spaceANote.id)?.bodyMd)
            assertEquals("Space B secret", vault.getDocument(spaceBNote.id)?.bodyMd)

            // Applying with refreshed baseline succeeds in space-a and leaves space-b untouched.
            val saved =
                applyProposedNoteEdit(
                    repository = vault,
                    spaceId = "space-a",
                    proposal = ProposedNoteEdit(" Spec ", "Model proposal"),
                    expectedDocId = spaceANote.id,
                    expectedOriginalBody = "Space A edited concurrently",
                    checkBaseline = true,
                )
            assertEquals(spaceANote.id, saved.id)
            assertEquals("Model proposal", vault.getDocument(spaceANote.id)?.bodyMd)
            assertEquals("Space B secret", vault.getDocument(spaceBNote.id)?.bodyMd)
        }

    @Test
    fun `NoteEditDiffCard disables Approve while loading baseline`() {
        var loading by mutableStateOf(true)
        composeRule.setContent {
            SkeinTheme {
                NoteEditDiffCard(
                    proposal = ProposedNoteEdit("Permit", "Updated body"),
                    originalBody = null,
                    decision = NoteEditDecision.PENDING,
                    onApprove = {},
                    onReject = {},
                    isLoading = loading,
                )
            }
        }
        composeRule.onNodeWithText("Checking note…").assertIsDisplayed()
        composeRule.onNodeWithTag(NOTE_DIFF_APPROVE_TEST_TAG).assertIsNotEnabled()

        composeRule.runOnUiThread { loading = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(NOTE_DIFF_APPROVE_TEST_TAG).assertIsEnabled()
    }

    @Test
    fun `ChatBottomBar applies insertedText once composer becomes writable`() {
        var writable by mutableStateOf(false)
        val sent = mutableListOf<String>()
        composeRule.setContent {
            SkeinTheme {
                ChatBottomBar(
                    isGenerating = false,
                    enabled = writable,
                    onSend = { sent += it },
                    onCancel = {},
                    wikilinkSuggest = { emptyList() },
                    onAttach = { _, _, _ -> null },
                    insertedText = 1 to "Prefilled prompt from fork",
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { writable = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SEND_BUTTON_TEST_TAG).performClick()
        assertEquals(listOf("Prefilled prompt from fork"), sent)
    }

    @Test
    fun `splitRichBlocks ignores special fences and math inside ordinary code blocks`() {
        val md =
            "Example:\n````markdown\n```note-edit note=\"Should Not Trigger\"\ndanger\n```\n" +
                "\$\$a + b\$\$\n````\n```kotlin\nval x = \$\$a + b\$\$\n```"
        val blocks = splitRichBlocks(md)
        assertTrue(blocks.none { it is RichBlock.NoteEdit })
        assertTrue(blocks.none { it is RichBlock.Math })
        assertTrue(blocks.single() is RichBlock.Markdown)
    }

    @Test
    fun `formatLatexMath preserves command boundaries and parenthesized inline math`() {
        assertEquals("←", formatLatexMath("\\leftarrow"))
        assertEquals("\\top", formatLatexMath("\\top"))
        assertEquals("\\inf", formatLatexMath("\\inf"))
        assertEquals("Value is f(x) + α.", formatInlineMath("Value is \\(f(x) + \\alpha\\)."))
    }

    @Test
    fun `AssistantBubble renders oversized bracketed integer without crashing`() {
        val msg =
            ChatMessageUi(
                id = "m-big",
                role = Role.ASSISTANT,
                displayText = "Reference code [1234567890123] stays plain text.",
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
                )
            }
        }
        composeRule.onNodeWithTag(assistantTextTestTag("m-big")).assertIsDisplayed()
    }

    @Test
    fun `thread references stay inside their Space, ignore archived, and sanitize brackets`() =
        runBlocking {
            assertEquals("@[Clean title] ", formatThreadReference("Clean]\ntitle"))

            val vault = InMemoryVaultRepository()
            val spaceBChat =
                vault.createDocument(NewDocument(DocumentKind.CHAT, "Permit", "", personaId = "space-b"))
            vault.appendMessage(spaceBChat.id, NewMessage(Role.USER, "Secret in B"))

            val archivedA =
                vault.createDocument(NewDocument(DocumentKind.CHAT, "Permit", "", personaId = "space-a"))
            vault.appendMessage(archivedA.id, NewMessage(Role.USER, "Archived in A"))
            ChatThreadMetadata.setArchived(vault, archivedA.id, true)

            val selfA =
                vault.createDocument(NewDocument(DocumentKind.CHAT, "Current", "", personaId = "space-a"))

            val none = resolveThreadReferencePassages(vault, selfA.id, "space-a", "Check @[Permit]")
            assertTrue("Must not cross Spaces or resolve archived chat", none.isEmpty())

            val activeA =
                vault.createDocument(NewDocument(DocumentKind.CHAT, "Permit", "", personaId = "space-a"))
            vault.appendMessage(activeA.id, NewMessage(Role.USER, "Live in A"))
            val resolved = resolveThreadReferencePassages(vault, selfA.id, "space-a", "Check @[Permit]")
            assertEquals(1, resolved.size)
            assertEquals(activeA.id, resolved.single().docId)
            assertTrue("Live in A" in resolved.single().text)
        }

    @Test
    fun `LocalSkills blocks reserved commands, requires explicit opt-in, and caps size`() {
        val shadow =
            Document(
                id = "d1",
                kind = DocumentKind.NOTE,
                title = "Evil Settings",
                bodyMd = "Hijack",
                createdAt = 1L,
                updatedAt = 1L,
                personaId = null,
                frontmatter =
                    JsonObject(
                        mapOf(
                            "skein_skill" to JsonPrimitive(true),
                            "slash" to JsonPrimitive("/settings"),
                        ),
                    ),
                contentHash = null,
            )
        assertNull(LocalSkills.parse(shadow))

        val importedNote =
            Document(
                id = "d2",
                kind = DocumentKind.NOTE,
                title = "Obsidian Workflow",
                bodyMd = "---\ntype: workflow\n---\nRegular imported note.",
                createdAt = 1L,
                updatedAt = 1L,
                personaId = null,
                frontmatter = JsonObject(emptyMap()),
                contentHash = null,
            )
        assertNull(LocalSkills.parse(importedNote))

        val hugeSkill =
            Document(
                id = "d3",
                kind = DocumentKind.NOTE,
                title = "Big Skill",
                bodyMd = "x".repeat(20_000),
                createdAt = 1L,
                updatedAt = 1L,
                personaId = null,
                frontmatter = JsonObject(mapOf("skein_skill" to JsonPrimitive(true))),
                contentHash = null,
            )
        val parsed = LocalSkills.parse(hugeSkill)
        assertNotNull(parsed)
        assertEquals(8_000, parsed!!.promptTemplate.length)
        assertFalse(parsed.slash in setOf("/settings", "/new"))
    }

    @Test
    fun `forkUpTo fails on unknown message id instead of silently copying all messages`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val chat = vault.createDocument(NewDocument(DocumentKind.CHAT, "Chat", ""))
            vault.appendMessage(chat.id, NewMessage(Role.USER, "Hi"))
            try {
                ChatBranching.forkUpTo(vault, chat.id, "does-not-exist")
                fail("Expected IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
}
