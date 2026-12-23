package app.skein.feature.chat

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinContextChip
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.designsystem.theme.SkeinThemeMode
import app.skein.core.model.DocumentKind
import app.skein.core.model.EngineState
import app.skein.core.model.InferenceEngine
import app.skein.core.model.ModelId
import app.skein.core.model.NewDocument
import app.skein.core.model.NewMessage
import app.skein.core.model.Prompt
import app.skein.core.model.Role
import app.skein.core.model.SamplingParams
import app.skein.core.model.StopReason
import app.skein.core.model.Token
import app.skein.core.model.TokenBudget
import app.skein.feature.shell.container.ChatHistoryItem
import app.skein.feature.shell.container.SkeinDestination
import app.skein.feature.shell.container.SkeinDrawerContent
import app.skein.feature.shell.container.SkeinSpace
import app.skein.testing.FakeInferenceEngine
import app.skein.testing.FakeRetrievalService
import app.skein.testing.InMemoryVaultRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class T3CodeFeaturesTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `chat thread metadata persists pin archive and model while preserving knowledge setting`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val chat = vault.createDocument(NewDocument(DocumentKind.CHAT, "Field notes", ""))
            ChatKnowledge.setEnabled(vault, chat.id, false)

            ChatThreadMetadata.setPinned(vault, chat.id, true)
            ChatThreadMetadata.setModelId(vault, chat.id, "gemma-2b")
            var doc = requireNotNull(vault.getDocument(chat.id))
            assertTrue(ChatThreadMetadata.isPinned(doc))
            assertFalse(ChatThreadMetadata.isArchived(doc))
            assertEquals("gemma-2b", ChatThreadMetadata.modelId(doc))
            assertFalse(ChatKnowledge.enabled(doc))

            // Archiving automatically unpins.
            ChatThreadMetadata.setArchived(vault, chat.id, true)
            doc = requireNotNull(vault.getDocument(chat.id))
            assertFalse(ChatThreadMetadata.isPinned(doc))
            assertTrue(ChatThreadMetadata.isArchived(doc))

            // Pinning automatically unarchives.
            ChatThreadMetadata.setPinned(vault, chat.id, true)
            doc = requireNotNull(vault.getDocument(chat.id))
            assertTrue(ChatThreadMetadata.isPinned(doc))
            assertFalse(ChatThreadMetadata.isArchived(doc))

            // Clearing model id removes the key cleanly.
            ChatThreadMetadata.setModelId(vault, chat.id, null)
            doc = requireNotNull(vault.getDocument(chat.id))
            assertNull(ChatThreadMetadata.modelId(doc))
        }

    @Test
    fun `send pipeline resolves per-chat model override from thread metadata`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val chat = vault.createDocument(NewDocument(DocumentKind.CHAT, "Model switch", ""))
            ChatKnowledge.setEnabled(vault, chat.id, false)
            ChatThreadMetadata.setModelId(vault, chat.id, "custom-model-id")

            val seenOverrides = mutableListOf<ModelId?>()
            val pipeline =
                SendPipeline(
                    vaultRepository = vault,
                    retrievalService = FakeRetrievalService(),
                    promptAssembler = SimplePromptAssembler(),
                    engine = FakeInferenceEngine(),
                    personaProvider = { null },
                    budgetFor = { _, _ -> TokenBudget(16_384, 1024, 3072) },
                    countTokens = { it.length / 4 },
                    selectModelForChat = { _, override ->
                        seenOverrides += override
                        TurnModelSelection(override ?: "default") {}
                    },
                )

            val prepared = pipeline.admit(chat.id, "hello")
            assertEquals(listOf("custom-model-id"), seenOverrides)
            assertEquals("custom-model-id", prepared.selectedModel?.modelId)
        }

    @Test
    fun `queued follow-up dispatches automatically after active turn completes and clears on lock`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val vault = InMemoryVaultRepository()
            val chat = vault.createDocument(NewDocument(DocumentKind.CHAT, "Queue chat", ""))
            ChatKnowledge.setEnabled(vault, chat.id, false)

            val releaseFirst = CompletableDeferred<Unit>()
            val firstStarted = CompletableDeferred<Unit>()
            val secondCompleted = CompletableDeferred<Unit>()
            var turnIndex = 0
            val engine =
                object : InferenceEngine by FakeInferenceEngine() {
                    override fun stream(
                        prompt: Prompt,
                        params: SamplingParams,
                    ): Flow<Token> =
                        flow {
                            val current = ++turnIndex
                            if (current == 1) {
                                firstStarted.complete(Unit)
                                emit(Token.Text("first reply", id = 1))
                                releaseFirst.await()
                                emit(Token.Done(StopReason.EOS, 10, 2, 10L, 20f))
                            } else {
                                emit(Token.Text("second reply", id = 2))
                                emit(Token.Done(StopReason.EOS, 10, 2, 10L, 20f))
                                secondCompleted.complete(Unit)
                            }
                        }
                }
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
            val controller = ChatTurnController(vault, pipeline, 9, { 9 }, { null }, scope)
            try {
                controller.enqueue(chat.id, "first question").await()
                withTimeout(5_000) { firstStarted.await() }

                assertTrue(controller.queueFollowUp(chat.id, "follow up question"))
                assertTrue(controller.queueFollowUp(chat.id, "cancel me"))
                val queued = controller.state(chat.id).value.queuedFollowUps
                assertEquals(listOf("follow up question", "cancel me"), queued.map { it.text })

                controller.cancelQueuedFollowUp(chat.id, queued[1].id)
                assertEquals(
                    listOf("follow up question"),
                    controller
                        .state(chat.id)
                        .value.queuedFollowUps
                        .map { it.text },
                )

                releaseFirst.complete(Unit)
                withTimeout(5_000) { secondCompleted.await() }

                // Wait for persistence of the second assistant message.
                withTimeout(5_000) {
                    while (vault.listMessages(chat.id).size < 4) {
                        kotlinx.coroutines.delay(20)
                    }
                }
                val messages = vault.listMessages(chat.id)
                assertEquals(
                    listOf("first question", "first reply", "follow up question", "second reply"),
                    messages.map { it.contentMd },
                )
                assertTrue(
                    controller
                        .state(chat.id)
                        .value.queuedFollowUps
                        .isEmpty(),
                )

                // Lock clears queued follow-ups from memory.
                assertTrue(controller.queueFollowUp(chat.id, "sensitive draft"))
                controller.onLockingHigh(9, 500)
                controller.close()
                assertTrue(
                    controller
                        .state(chat.id)
                        .value.queuedFollowUps
                        .isEmpty(),
                )
            } finally {
                controller.close()
                scope.cancel()
            }
        }

    @Test
    fun `findChatMatches finds case-insensitive occurrences and highlightSearchText adds spans`() {
        val messages =
            listOf(
                ChatMessageUi("m1", Role.USER, "Check Copper wiring and copper pipes", false, emptyMap(), 1L),
                ChatMessageUi("m2", Role.ASSISTANT, "No match here", false, emptyMap(), 2L),
                ChatMessageUi("m3", Role.ASSISTANT, "COPPER cost is $120", false, emptyMap(), 3L),
            )
        val matches = findChatMatches(messages, "copper")
        assertEquals(3, matches.size)
        assertEquals(listOf("m1", "m1", "m3"), matches.map { it.messageId })
        assertEquals(listOf(0, 1, 0), matches.map { it.occurrenceInMessage })
        assertTrue(findChatMatches(messages, "   ").isEmpty())

        val highlighted =
            highlightSearchText(
                source = AnnotatedString("Alpha beta alpha"),
                query = "alpha",
                highlightColor = Color.Gray,
                activeColor = Color.Blue,
                activeTextColor = Color.White,
                activeOccurrence = 1,
            )
        assertEquals(2, highlighted.spanStyles.size)
        assertEquals(Color.Gray, highlighted.spanStyles[0].item.background)
        assertEquals(Color.Blue, highlighted.spanStyles[1].item.background)
        assertEquals(Color.White, highlighted.spanStyles[1].item.color)
    }

    @Test
    fun `in-composer model picker lists installed models and notifies selection`() {
        val selected = mutableListOf<String>()
        var manageClicked = false
        composeRule.setContent {
            SkeinTheme {
                ChatModelIndicator(
                    status = ChatModelStatus.Observed(EngineState.READY, "Qwen 3B"),
                    compact = true,
                    selectedModelName = "Qwen 3B",
                    availableModels =
                        listOf(
                            ChatModelChoice("m1", "Qwen 3B", isSelected = true, isLoaded = true),
                            ChatModelChoice("m2", "Gemma 4B", isSelected = false, isLoaded = false),
                        ),
                    onSelectModel = { selected += it },
                    onManageModels = { manageClicked = true },
                )
            }
        }
        composeRule.onNodeWithTag(CHAT_MODEL_STATUS_TEST_TAG).performClick()
        composeRule.onNodeWithText("Gemma 4B").assertIsDisplayed().performClick()
        assertEquals(listOf("m2"), selected)

        composeRule.onNodeWithTag(CHAT_MODEL_STATUS_TEST_TAG).performClick()
        composeRule.onNodeWithText("Manage models…").assertIsDisplayed().performClick()
        assertTrue(manageClicked)
    }

    @Test
    fun `typing slash in composer clears slash and triggers command palette callback`() {
        var slashOpened = false
        composeRule.setContent {
            SkeinTheme {
                ChatBottomBar(
                    isGenerating = false,
                    onSend = {},
                    onCancel = {},
                    wikilinkSuggest = { emptyList() },
                    onAttach = { _, _, _ -> null },
                    onSlashCommand = { slashOpened = true },
                )
            }
        }
        composeRule.onNodeWithTag(COMPOSER_TEST_TAG).performTextInput("/")
        assertTrue(slashOpened)
    }

    @Test
    fun `in-thread find bar counts matches steps previous and next and closes`() {
        val vault = InMemoryVaultRepository()
        val chat =
            runBlocking {
                vault.createDocument(NewDocument(DocumentKind.CHAT, "Drywall", "")).also { doc ->
                    vault.appendMessage(doc.id, NewMessage(Role.USER, "Check drywall quote"))
                    vault.appendMessage(doc.id, NewMessage(Role.ASSISTANT, "Drywall total is 450"))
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
        var open = true
        composeRule.setContent {
            SkeinTheme {
                ChatScreen(
                    docId = chat.id,
                    vaultRepository = vault,
                    sendPipeline = pipeline,
                    onOpenSource = {},
                    wikilinkSuggest = { emptyList() },
                    findOpen = open,
                    onFindOpenChange = { open = it },
                )
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(
                    androidx.compose.ui.test
                        .hasText("Check drywall quote"),
                ).fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithTag(CHAT_FIND_FIELD_TEST_TAG).performTextInput("drywall")
        composeRule.onNodeWithTag(CHAT_FIND_COUNT_TEST_TAG).assertTextContains("2 / 2")
        composeRule.onNodeWithTag(CHAT_FIND_PREV_TEST_TAG).performClick()
        composeRule.onNodeWithTag(CHAT_FIND_COUNT_TEST_TAG).assertTextContains("1 / 2")
        composeRule.onNodeWithTag(CHAT_FIND_NEXT_TEST_TAG).performClick()
        composeRule.onNodeWithTag(CHAT_FIND_COUNT_TEST_TAG).assertTextContains("2 / 2")
        composeRule.onNodeWithTag(CHAT_FIND_CLOSE_TEST_TAG).performClick()
        assertFalse(open)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w412dp-h915dp-port-420dpi")
    fun `composer shows queue button while generating and renders queued follow-ups`() {
        val queued = mutableListOf<String>()
        val removed = mutableListOf<String>()
        composeRule.setContent {
            SkeinTheme(mode = SkeinThemeMode.DARK) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize()) {
                        ChatBottomBar(
                            isGenerating = true,
                            onSend = {},
                            onCancel = {},
                            wikilinkSuggest = { emptyList() },
                            onAttach = { _, _, _ -> null },
                            onQueueFollowUp = { queued += it },
                            queuedFollowUps = listOf(QueuedFollowUp("q1", "Next step please")),
                            onCancelQueuedFollowUp = { removed += it },
                            controls = {
                                SkeinContextChip(label = "Knowledge on", onClick = {})
                                ChatModelIndicator(
                                    status = ChatModelStatus.Observed(EngineState.GENERATING, "Qwen2.5-3B"),
                                    ownedTurn = ChatTurnState.Streaming("..."),
                                    compact = true,
                                    selectedModelName = "Qwen2.5-3B",
                                    availableModels = listOf(ChatModelChoice("m1", "Qwen2.5-3B", true, true)),
                                    onSelectModel = {},
                                )
                            },
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag(QUEUED_FOLLOWUP_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Next step please").assertIsDisplayed()
        composeRule.onNodeWithTag(QUEUE_BUTTON_TEST_TAG).assertDoesNotExist()

        composeRule.onNodeWithTag(COMPOSER_TEST_TAG).performTextInput("Follow up now")
        composeRule.onNodeWithTag(QUEUE_BUTTON_TEST_TAG).assertIsDisplayed()
        maybeSavePreview("t3-composer-queued.png")
        composeRule.onNodeWithTag(QUEUE_BUTTON_TEST_TAG).performClick()
        assertEquals(listOf("Follow up now"), queued)

        composeRule.onNodeWithContentDescription("Remove queued message").performClick()
        assertEquals(listOf("q1"), removed)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w412dp-h915dp-port-420dpi")
    fun `renders find bar, model picker, queued strip, and grouped sidebar cleanly`() {
        val vault = InMemoryVaultRepository()
        val chat =
            runBlocking {
                vault.createDocument(NewDocument(DocumentKind.CHAT, "Drywall scope", "")).also { doc ->
                    vault.appendMessage(doc.id, NewMessage(Role.USER, "Check the drywall scope and change order."))
                    vault.appendMessage(
                        doc.id,
                        NewMessage(
                            Role.ASSISTANT,
                            "The drywall scope covers level 4 finish in hallway B. No extra change order is signed yet.",
                        ),
                    )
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
        composeRule.setContent {
            SkeinTheme(mode = SkeinThemeMode.DARK) {
                Surface(Modifier.fillMaxSize()) {
                    ChatScreen(
                        docId = chat.id,
                        vaultRepository = vault,
                        sendPipeline = pipeline,
                        onOpenSource = {},
                        wikilinkSuggest = { emptyList() },
                        modelStatus = ChatModelStatus.Observed(EngineState.READY, "Qwen2.5-3B"),
                        selectedModelName = "Qwen2.5-3B",
                        availableModels =
                            listOf(
                                ChatModelChoice("m1", "Qwen2.5-3B", isSelected = true, isLoaded = true),
                                ChatModelChoice("m2", "Gemma4-E2B", isSelected = false, isLoaded = false),
                            ),
                        onSelectModel = {},
                        onManageModels = {},
                        findOpen = true,
                        onFindOpenChange = {},
                        contextChip = {
                            SkeinContextChip(label = "Knowledge on", onClick = {})
                        },
                    )
                }
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(
                    androidx.compose.ui.test
                        .hasText("Check the drywall scope", substring = true),
                ).fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithTag(CHAT_FIND_FIELD_TEST_TAG).performTextInput("drywall")
        composeRule.onNodeWithTag(CHAT_FIND_COUNT_TEST_TAG).assertTextContains("2 / 2")
        maybeSavePreview("t3-chat-find-and-picker.png")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w412dp-h915dp-port-420dpi")
    fun `renders space-grouped, pinned, and archived sidebar cleanly`() {
        val now = 1_800_000_000_000L
        composeRule.setContent {
            SkeinTheme(mode = SkeinThemeMode.DARK) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.width(320.dp)) {
                        SkeinDrawerContent(
                            destination = SkeinDestination.CHAT,
                            onNavigate = {},
                            onNewChat = {},
                            onSearch = {},
                            history =
                                listOf(
                                    ChatHistoryItem(
                                        id = "p1",
                                        title = "Permit follow-up",
                                        lastMessageAtMillis = now,
                                        timeLabel = "9:41",
                                        spaceId = "s2",
                                        spaceName = "BuildOS-Wiki",
                                        isPinned = true,
                                        isSelected = true,
                                        onOpen = {},
                                        onTogglePin = {},
                                        onToggleArchive = {},
                                    ),
                                    ChatHistoryItem(
                                        id = "w1",
                                        title = "Drywall RFI checklist",
                                        lastMessageAtMillis = now - 60_000L,
                                        timeLabel = "9:40",
                                        spaceId = "s2",
                                        spaceName = "BuildOS-Wiki",
                                        onOpen = {},
                                        onTogglePin = {},
                                        onToggleArchive = {},
                                    ),
                                    ChatHistoryItem(
                                        id = "per1",
                                        title = "Weekend notes",
                                        lastMessageAtMillis = now - 120_000L,
                                        timeLabel = "9:39",
                                        spaceId = "s1",
                                        spaceName = "Personal",
                                        onOpen = {},
                                        onTogglePin = {},
                                        onToggleArchive = {},
                                    ),
                                    ChatHistoryItem(
                                        id = "a1",
                                        title = "Closed bid 2025",
                                        lastMessageAtMillis = now - 300_000L,
                                        timeLabel = "Mon",
                                        spaceId = "s2",
                                        spaceName = "BuildOS-Wiki",
                                        isArchived = true,
                                        onOpen = {},
                                    ),
                                ),
                            spaces =
                                listOf(
                                    SkeinSpace("s1", "Personal", isSelected = true, onSelect = {}),
                                    SkeinSpace("s2", "BuildOS-Wiki", isSelected = false, onSelect = {}),
                                ),
                            now = { now },
                            zone = ZoneOffset.UTC,
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithText("Pinned").assertIsDisplayed()
        composeRule.onNodeWithText("BuildOS-Wiki").assertIsDisplayed()
        composeRule.onNodeWithText("Archived").assertIsDisplayed()
        maybeSavePreview("t3-sidebar-grouped.png")
    }

    private fun maybeSavePreview(filename: String) {
        val dir = System.getenv("SKEIN_T3_PREVIEW_DIR")?.takeIf { it.isNotBlank() } ?: return
        val out = File(dir, filename)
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
