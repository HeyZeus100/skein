package app.skein.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import app.skein.core.designsystem.theme.ChatActivityDisplayMode
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.model.Capability
import app.skein.core.model.DocumentKind
import app.skein.core.model.Model
import app.skein.core.model.ModelFormat
import app.skein.core.model.NewDocument
import app.skein.core.model.NewMessage
import app.skein.core.model.Role
import app.skein.core.model.TokenBudget
import app.skein.testing.FakeInferenceEngine
import app.skein.testing.FakeRetrievalService
import app.skein.testing.InMemoryVaultRepository
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WaveAFeaturesTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `forkUpTo and forkBeforeForEdit copy exact message prefixes and preserve preferences`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val src = vault.createDocument(NewDocument(DocumentKind.CHAT, "Estimate", ""))
            ChatKnowledge.setEnabled(vault, src.id, false)
            ChatThreadMetadata.setModelId(vault, src.id, "qwen-3b")
            val u1 = vault.appendMessage(src.id, NewMessage(Role.USER, "First question"))
            val a1 = vault.appendMessage(src.id, NewMessage(Role.ASSISTANT, "First answer"))
            val u2 = vault.appendMessage(src.id, NewMessage(Role.USER, "Second question"))
            vault.appendMessage(src.id, NewMessage(Role.ASSISTANT, "Second answer"))

            val branched = ChatBranching.forkUpTo(vault, src.id, a1.id)
            assertEquals(listOf("First question", "First answer"), vault.listMessages(branched.id).map { it.contentMd })
            assertEquals("qwen-3b", ChatThreadMetadata.modelId(branched))
            assertEquals(false, ChatKnowledge.enabled(branched))

            val (edited, originalText) = ChatBranching.forkBeforeForEdit(vault, src.id, u2.id)
            assertEquals("Second question", originalText)
            assertEquals(listOf("First question", "First answer"), vault.listMessages(edited.id).map { it.contentMd })
            // Original thread remains untouched.
            assertEquals(4, vault.listMessages(src.id).size)
            assertNotNull(u1.id)
        }

    @Test
    fun `side chat sets parent link and deletes itself only when closed unused`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val parent = vault.createDocument(NewDocument(DocumentKind.CHAT, "Main thread", ""))
            val unused = ChatBranching.createSideChat(vault, parent.id)
            assertEquals(parent.id, ChatThreadMetadata.parentChatId(unused))
            ChatBranching.deleteIfUnusedSideChat(vault, unused.id)
            assertNull(vault.getDocument(unused.id))

            val used = ChatBranching.createSideChat(vault, parent.id)
            vault.appendMessage(used.id, NewMessage(Role.USER, "Quick check"))
            ChatBranching.deleteIfUnusedSideChat(vault, used.id)
            assertNotNull(vault.getDocument(used.id))
        }

    @Test
    fun `thread reference trigger parsing and SendPipeline injection work end to end`() =
        runBlocking {
            assertEquals(ThreadRefTrigger(0, "est"), findThreadRefTrigger("@est"))
            assertEquals(ThreadRefTrigger(6, "build"), findThreadRefTrigger("check @build"))
            assertNull(findThreadRefTrigger("email@example.com"))
            assertNull(findThreadRefTrigger("@[Done] next"))
            assertEquals(
                listOf("Permit thread", "Drywall"),
                extractThreadReferences("Compare @[Permit thread] and @[Drywall]"),
            )

            val vault = InMemoryVaultRepository()
            val refChat = vault.createDocument(NewDocument(DocumentKind.CHAT, "Permit thread", ""))
            vault.appendMessage(refChat.id, NewMessage(Role.USER, "When is inspection?"))
            vault.appendMessage(refChat.id, NewMessage(Role.ASSISTANT, "Tuesday at 9am"))

            val mainChat = vault.createDocument(NewDocument(DocumentKind.CHAT, "Daily summary", ""))
            ChatKnowledge.setEnabled(vault, mainChat.id, false)

            val engine = FakeInferenceEngine()
            engine.load(
                Model(
                    id = "fake",
                    name = "Fake",
                    path = "/tmp/fake.gguf",
                    sha256 = "a".repeat(64),
                    format = ModelFormat.GGUF,
                    capabilities = setOf(Capability.TEXT),
                    sizeBytes = 100L,
                    contextLength = 4096,
                ),
            )
            val pipeline =
                SendPipeline(
                    vaultRepository = vault,
                    retrievalService = FakeRetrievalService(),
                    promptAssembler = SimplePromptAssembler(),
                    engine = engine,
                    personaProvider = { null },
                    budgetFor = { _, _ -> TokenBudget(16_384, 1024, 3072) },
                    countTokens = { it.length / 4 },
                )

            pipeline.send(mainChat.id, "Summarize @[Permit thread] for me").toList()
            val outcome = requireNotNull(pipeline.lastOutcome.value)
            assertTrue(outcome.retrieved.any { it.docId == refChat.id && "Tuesday at 9am" in it.text })
            assertTrue(outcome.activitySteps.any { it.label == "Referenced threads" && it.succeeded })
        }

    @Test
    fun `activity summary row respects display modes and expands details on tap`() {
        val steps =
            listOf(
                TurnActivityStep(
                    "Searched Knowledge",
                    "2 notes · 3 passages",
                    durationMs = 25L,
                    succeeded = true,
                    sources = listOf("Spec A", "Spec B"),
                ),
                TurnActivityStep("Context check", "1 passage skipped", durationMs = 5L, succeeded = false),
            )
        assertEquals(2, visibleActivitySteps(steps, ChatActivityDisplayMode.SHOW_ALL).size)
        assertEquals(1, visibleActivitySteps(steps, ChatActivityDisplayMode.HIDE_SUCCESSFUL).size)
        assertTrue(visibleActivitySteps(steps, ChatActivityDisplayMode.HIDE_ALL).isEmpty())
        assertTrue(visibleActivitySteps(steps, ChatActivityDisplayMode.ZEN).isEmpty())

        composeRule.setContent {
            SkeinTheme {
                ActivitySummaryRow(steps = steps, mode = ChatActivityDisplayMode.SHOW_ALL)
            }
        }
        composeRule.onNodeWithTag(ACTIVITY_SUMMARY_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(ACTIVITY_DETAILS_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(ACTIVITY_SUMMARY_TEST_TAG).performClick()
        composeRule.onNodeWithTag(ACTIVITY_DETAILS_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Spec A, Spec B").assertIsDisplayed()
    }

    @Test
    fun `at-mention popup inserts thread reference chip into composer`() {
        val sent = mutableListOf<String>()
        composeRule.setContent {
            SkeinTheme {
                ChatBottomBar(
                    isGenerating = false,
                    onSend = { sent += it },
                    onCancel = {},
                    wikilinkSuggest = { emptyList() },
                    onAttach = { _, _, _ -> null },
                    threadSuggest = { q ->
                        listOf(ThreadRefSuggestion("c1", "Permit checklist"))
                            .filter { it.title.contains(q, ignoreCase = true) }
                    },
                )
            }
        }
        composeRule.onNodeWithTag(COMPOSER_TEST_TAG).performTextInput("Check @Per")
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(
                    androidx.compose.ui.test
                        .hasTestTag(threadRefRowTestTag(0)),
                ).fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithTag(threadRefRowTestTag(0)).performClick()
        composeRule.onNodeWithTag(SEND_BUTTON_TEST_TAG).performClick()
        assertEquals(listOf("Check @[Permit checklist] "), sent)
    }

    @Test
    fun `side chat dialog shows Add to chat once an assistant reply exists`() {
        val vault = InMemoryVaultRepository()
        val side =
            runBlocking {
                val parent = vault.createDocument(NewDocument(DocumentKind.CHAT, "Parent", ""))
                ChatBranching.createSideChat(vault, parent.id).also {
                    vault.appendMessage(it.id, NewMessage(Role.USER, "Clarify code section"))
                    vault.appendMessage(it.id, NewMessage(Role.ASSISTANT, "Section 4.2 requires 5/8 Type X."))
                }
            }
        val pipeline =
            SendPipeline(
                vaultRepository = vault,
                retrievalService = FakeRetrievalService(),
                promptAssembler = SimplePromptAssembler(),
                engine = FakeInferenceEngine(),
                personaProvider = { null },
                budgetFor = { _, _ -> TokenBudget(16_384, 1024, 3072) },
                countTokens = { it.length / 4 },
            )
        val added = mutableListOf<String>()
        var dismissed = false
        composeRule.setContent {
            SkeinTheme {
                SideChatDialog(
                    sideChatId = side.id,
                    vaultRepository = vault,
                    sendPipeline = pipeline,
                    onOpenSource = {},
                    onAddToParent = { added += it },
                    onDismiss = { dismissed = true },
                )
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(
                    androidx.compose.ui.test
                        .hasTestTag(SIDE_CHAT_ADD_TO_CHAT_TEST_TAG),
                ).fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithTag(SIDE_CHAT_ADD_TO_CHAT_TEST_TAG).performClick()
        assertEquals(listOf("Section 4.2 requires 5/8 Type X."), added)
        assertTrue(dismissed)
    }
}
