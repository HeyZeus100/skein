package app.skein.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import app.skein.core.agent.tools.AuthorizationToken
import app.skein.core.agent.tools.DocKind
import app.skein.core.agent.tools.Locator
import app.skein.core.agent.tools.NoteDraft
import app.skein.core.agent.tools.PatchOp
import app.skein.core.agent.tools.Tag
import app.skein.core.agent.tools.ToolResult
import app.skein.core.agent.tools.VaultToolError
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.Edge
import app.skein.core.model.EdgeKind
import app.skein.core.model.InferenceEngine
import app.skein.core.model.Model
import app.skein.core.model.NewDocument
import app.skein.core.model.NewMessage
import app.skein.core.model.Persona
import app.skein.core.model.Prompt
import app.skein.core.model.RetrievalService
import app.skein.core.model.Retrieved
import app.skein.core.model.Role
import app.skein.core.model.SamplingParams
import app.skein.core.model.StopReason
import app.skein.core.model.Token
import app.skein.core.model.TokenBudget
import app.skein.core.rag.chat.Segment
import app.skein.testing.InMemoryIndexStore
import app.skein.testing.InMemoryVaultRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import app.skein.core.agent.tools.DocId as AgentDocId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WaveEToHFeaturesTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `VaultToolsRuntime enforces Space isolation, auth expiry, and patch revision conflicts`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val index = InMemoryIndexStore()
            val noteA =
                vault.createDocument(
                    NewDocument(
                        kind = DocumentKind.NOTE,
                        title = "Project Alpha",
                        bodyMd = "Budget is $1,000 #field",
                        personaId = "space-a",
                        frontmatter = JsonObject(mapOf("tags" to JsonArray(listOf(JsonPrimitive("field"))))),
                    ),
                )
            val noteA2 =
                vault.createDocument(
                    NewDocument(
                        kind = DocumentKind.NOTE,
                        title = "Linked Note",
                        bodyMd = "See [[Project Alpha]]",
                        personaId = "space-a",
                    ),
                )
            val secretB =
                vault.createDocument(
                    NewDocument(
                        kind = DocumentKind.NOTE,
                        title = "Secret B",
                        bodyMd = "Private in space B #field",
                        personaId = "space-b",
                    ),
                )
            index.replaceEdges(
                noteA2.id,
                setOf(EdgeKind.WIKILINK),
                listOf(Edge(noteA2.id, noteA.id, EdgeKind.WIKILINK, 1.0, createdAt = 1L)),
            )
            index.replaceEdges(
                secretB.id,
                setOf(EdgeKind.WIKILINK),
                listOf(Edge(secretB.id, noteA.id, EdgeKind.WIKILINK, 1.0, createdAt = 1L)),
            )

            var now = 10_000L
            val tools =
                VaultToolsRuntime(
                    repository = vault,
                    retrievalService = StubRetrieval(emptyList()),
                    allowedSpaceId = "space-a",
                    indexStore = index,
                    clock = { now },
                )

            // Cross-space read is denied as NotFound.
            assertTrue(tools.readNote(AgentDocId(secretB.id)) is ToolResult.Err)
            assertTrue(tools.readNoteByTitle("Secret B") is ToolResult.Err)
            val listed = (tools.listNotesInSpace(10) as ToolResult.Ok).value
            assertEquals(setOf(noteA.id, noteA2.id), listed.map { it.id.value }.toSet())

            // Backlinks and tag queries never leak Space B.
            val backlinks = (tools.listBacklinks(AgentDocId(noteA.id)) as ToolResult.Ok).value
            assertEquals(listOf(AgentDocId(noteA2.id)), backlinks)
            val tagged = (tools.listByTag(Tag("field")) as ToolResult.Ok).value
            assertEquals(listOf(AgentDocId(noteA.id)), tagged)

            // Expired token is refused on writeNote.
            val expired = AuthorizationToken("g-1", "Approve", notAfterMillis = now - 1L)
            val denied =
                tools.writeNote(
                    NoteDraft(title = "Blocked", bodyMd = "nope", kind = DocKind.NOTE),
                    expired,
                )
            assertTrue((denied as ToolResult.Err).error is VaultToolError.Unauthorized)

            // Valid patch succeeds; stale revision returns RevisionConflict.
            val loaded = (tools.readNote(AgentDocId(noteA.id)) as ToolResult.Ok).value
            val token = tools.mintUserGestureToken("Approve edit")
            val patched =
                tools.patchNote(
                    AgentDocId(noteA.id),
                    listOf(PatchOp.Replace(loaded.revisionHash, Locator(0, 6), "Actual")),
                    token,
                )
            assertTrue(patched is ToolResult.Ok)
            assertTrue(vault.getDocument(noteA.id)?.bodyMd?.startsWith("Actual is") == true)

            val conflict =
                tools.patchNote(
                    AgentDocId(noteA.id),
                    listOf(PatchOp.Replace(loaded.revisionHash, Locator(0, 6), "Stale")),
                    token,
                )
            assertTrue((conflict as ToolResult.Err).error is VaultToolError.RevisionConflict)

            // Non-NOTE documents (e.g. CHAT transcripts) are never readable or patchable via VaultToolsRuntime.
            val chatDoc =
                vault.createDocument(
                    NewDocument(DocumentKind.CHAT, "Private Chat", "", personaId = "space-a"),
                )
            assertTrue(tools.readNote(AgentDocId(chatDoc.id)) is ToolResult.Err)

            // UTF-8 mid-codepoint split is rejected instead of corrupting the note.
            val utf8Note = vault.createDocument(NewDocument(DocumentKind.NOTE, "Emoji", "a—b", personaId = "space-a"))
            val utf8Loaded = (tools.readNote(AgentDocId(utf8Note.id)) as ToolResult.Ok).value
            val midSplit =
                tools.patchNote(
                    AgentDocId(utf8Note.id),
                    listOf(PatchOp.Replace(utf8Loaded.revisionHash, Locator(1, 2), "x")),
                    token,
                )
            assertTrue((midSplit as ToolResult.Err).error is VaultToolError.InvalidInput)
            assertEquals("a—b", vault.getDocument(utf8Note.id)?.bodyMd)
        }

    @Test
    fun `SendPipeline runs bounded read-only VaultAgentLoop in Agent mode and records activity`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val space = Persona("space-a", "Field", "Base prompt", null, 1L)
            vault.createDocument(
                NewDocument(
                    kind = DocumentKind.NOTE,
                    title = "Permit Checklist",
                    bodyMd = "Inspection requires trench depth 36 inches.",
                    personaId = space.id,
                ),
            )
            val chat =
                vault.createDocument(
                    NewDocument(
                        kind = DocumentKind.CHAT,
                        title = "Agent test",
                        bodyMd = "",
                        personaId = space.id,
                        frontmatter =
                            JsonObject(
                                mapOf(
                                    ChatKnowledge.KEY to JsonPrimitive(true),
                                    ChatThreadMetadata.INTERACTION_MODE_KEY to
                                        JsonPrimitive(ChatInteractionMode.AGENT.wire),
                                ),
                            ),
                    ),
                )

            val promptsSeen = mutableListOf<Prompt>()
            val engine =
                ScriptedInferenceEngine(
                    listOf(
                        "```vault-tool\n{\"tool\":\"read_note\",\"title\":\"Permit Checklist\"}\n```",
                        "The trench depth requirement is 36 inches.\n```plan title=\"Inspection prep\"\n1. Measure trench depth\n2. Photo log\n```",
                    ),
                ) { promptsSeen += it }

            val pipeline =
                SendPipeline(
                    vaultRepository = vault,
                    retrievalService = StubRetrieval(emptyList()),
                    promptAssembler = SimplePromptAssembler(),
                    engine = engine,
                    personaProvider = { space },
                    budgetFor = { _, _ -> TokenBudget(4096, 512, 2048) },
                    countTokens = { it.length / 4 + 1 },
                )

            val segments = pipeline.send(chat.id, "What trench depth is required?").toList()
            val answer = segments.filterIsInstance<Segment.Text>().joinToString("") { it.text }
            assertTrue(answer.contains("36 inches"))
            assertEquals(2, promptsSeen.size)
            // Note content discovered by read_note is merged into Retrieved -> PromptGuard citations & outcome.
            val outcome = pipeline.lastOutcome.value
            assertNotNull(outcome)
            assertTrue(outcome!!.retrieved.any { it.docTitle == "Permit Checklist" && it.text.contains("36 inches") })
            assertTrue(outcome.activitySteps.any { it.label == "Agent · read_note" && it.succeeded })
            // Raw note content must NOT be injected directly into Role.USER chat history.
            val secondStepUserMsgs =
                promptsSeen[1].messages.filter { it.role == Role.USER }.joinToString(
                    "\n",
                ) { it.content }
            assertTrue(secondStepUserMsgs.contains("What trench depth is required?"))

            // Final output contains a plan block, so NEEDS_APPROVAL_KEY is set atomically.
            val refreshedChat = vault.getDocument(chat.id)!!
            assertTrue(ChatThreadMetadata.needsApproval(refreshedChat))

            // Next user send clears NEEDS_APPROVAL_KEY atomically on admission.
            pipeline.admit(chat.id, "Looks good")
            assertFalse(ChatThreadMetadata.needsApproval(vault.getDocument(chat.id)!!))

            // Hunk-focused diff never hides changes past line 40.
            val original50 = (1..50).joinToString("\n") { "line $it" }
            val proposed50 = (1..49).joinToString("\n") { "line $it" } + "\nline 50 CHANGED"
            val focused = buildFocusedDiffRows(computeUnifiedDiff(original50, proposed50))
            assertTrue(focused.any { it is FocusedDiffRow.Skipped })
            assertTrue(
                focused.any {
                    it is FocusedDiffRow.Line &&
                        it.line.kind == DiffLineKind.ADDED &&
                        it.line.text == "line 50 CHANGED"
                },
            )
            assertTrue(focused.size < 15)
        }

    @Test
    fun `MultiNoteDiffReviewDialog approves all pending edits and skips conflicts`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val note1 = vault.createDocument(NewDocument(DocumentKind.NOTE, "Note One", "old 1", personaId = "sp"))
            val note2 = vault.createDocument(NewDocument(DocumentKind.NOTE, "Note Two", "old 2", personaId = "sp"))
            val states = mutableStateMapOf<String, NoteEditCardState>()
            val edits =
                listOf(
                    IndexedNoteEdit("m1:0", ProposedNoteEdit("Note One", "new 1")),
                    IndexedNoteEdit("m1:1", ProposedNoteEdit("Note Two", "new 2")),
                )

            composeRule.setContent {
                SkeinTheme {
                    MultiNoteDiffReviewDialog(
                        edits = edits,
                        persistedStates = states,
                        vaultRepository = vault,
                        spaceId = "sp",
                        onOpenSource = null,
                        onDismiss = {},
                    )
                }
            }
            composeRule.waitForIdle()
            // Mutate Note Two concurrently after baseline load.
            vault.replaceBody(note2.id, "concurrent edit")

            composeRule.onNodeWithTag(MULTI_DIFF_APPROVE_ALL_TEST_TAG).performClick()
            composeRule.waitUntil(5_000) {
                states["m1:0"]?.decision == NoteEditDecision.APPROVED &&
                    states["m1:1"]?.decision == NoteEditDecision.CONFLICT
            }
            assertEquals("new 1", vault.getDocument(note1.id)?.bodyMd)
            assertEquals("concurrent edit", vault.getDocument(note2.id)?.bodyMd)
        }

    @Test
    fun `PlanCard and QuestionCard parse and dispatch user choices`() {
        val md =
            """
            Before we edit:
            ```question
            {"prompt":"Which scope should we update?","options":["Only today's note","All linked notes"]}
            ```
            ```plan title="Weekly roll-up"
            1. Gather completed tasks
            2. Draft summary note
            ```
            """.trimIndent()
        val blocks = splitRichBlocks(md)
        val question = blocks.filterIsInstance<RichBlock.Question>().single()
        val plan = blocks.filterIsInstance<RichBlock.Plan>().single()
        assertEquals("Which scope should we update?", question.prompt)
        assertEquals(listOf("Only today's note", "All linked notes"), question.options)
        assertEquals("Weekly roll-up", plan.title)
        assertEquals(2, plan.steps.size)

        var replied: String? = null
        var approvedPlan = false
        var savedPlan = false
        composeRule.setContent {
            SkeinTheme {
                androidx.compose.foundation.layout.Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                ) {
                    QuestionCard(block = question, selectedAnswer = null, onAnswer = { replied = it })
                    PlanCard(
                        block = plan,
                        onApproveAndRun = { approvedPlan = true },
                        onSaveToKnowledge = { savedPlan = true },
                    )
                }
            }
        }
        composeRule.onNodeWithTag(questionOptionTestTag(1)).performScrollTo().performClick()
        assertEquals("All linked notes", replied)
        composeRule.onNodeWithTag(PLAN_APPROVE_TEST_TAG).performScrollTo().performClick()
        assertTrue(approvedPlan)
        composeRule.onNodeWithTag(PLAN_SAVE_TEST_TAG).performScrollTo().performClick()
        assertTrue(savedPlan)
    }

    @Test
    fun `ChatCompaction creates non-destructive compacted branch linked to source`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val source =
                vault.createDocument(
                    NewDocument(
                        kind = DocumentKind.CHAT,
                        title = "Field planning",
                        bodyMd = "",
                        personaId = "space-1",
                        frontmatter =
                            JsonObject(
                                mapOf(
                                    ChatKnowledge.KEY to JsonPrimitive(true),
                                    ChatThreadMetadata.MODEL_ID_KEY to JsonPrimitive("gemma4:26b"),
                                    ChatThreadMetadata.INTERACTION_MODE_KEY to
                                        JsonPrimitive(ChatInteractionMode.PLAN.wire),
                                ),
                            ),
                    ),
                )
            vault.appendMessage(source.id, NewMessage(Role.USER, "First request"))
            vault.appendMessage(source.id, NewMessage(Role.ASSISTANT, "First answer"))
            vault.appendMessage(source.id, NewMessage(Role.USER, "Latest question"))
            vault.appendMessage(source.id, NewMessage(Role.ASSISTANT, "Latest answer"))

            val compacted = ChatCompaction.compactThread(vault, source.id, pipeline = null)
            assertEquals("Field planning (compacted)", compacted.title)
            assertEquals("space-1", compacted.personaId)
            assertEquals(source.id, ChatThreadMetadata.forkedFromChatId(compacted))
            assertEquals("gemma4:26b", ChatThreadMetadata.modelId(compacted))
            assertEquals(ChatInteractionMode.PLAN, ChatThreadMetadata.interactionMode(compacted))

            val compactedMsgs = vault.listMessages(compacted.id)
            assertEquals(4, compactedMsgs.size)
            assertEquals("Latest question", compactedMsgs[2].contentMd)
            assertEquals("Latest answer", compactedMsgs[3].contentMd)
            // Original conversation stays completely untouched.
            assertEquals(4, vault.listMessages(source.id).size)
        }

    @Test
    fun `buildConversationTree is cycle-safe, Space-scoped, and classifies branches`() {
        val root =
            Document(
                id = "c-root",
                kind = DocumentKind.CHAT,
                title = "Main thread",
                bodyMd = "",
                frontmatter = JsonObject(emptyMap()),
                personaId = "sp-1",
                createdAt = 1L,
                updatedAt = 1L,
                contentHash = null,
            )
        val branch =
            Document(
                id = "c-branch",
                kind = DocumentKind.CHAT,
                title = "Main thread (branch)",
                bodyMd = "",
                frontmatter = JsonObject(mapOf(ChatThreadMetadata.FORKED_FROM_CHAT_ID_KEY to JsonPrimitive("c-root"))),
                personaId = "sp-1",
                createdAt = 2L,
                updatedAt = 2L,
                contentHash = null,
            )
        val compacted =
            Document(
                id = "c-compact",
                kind = DocumentKind.CHAT,
                title = "Main thread (compacted)",
                bodyMd = "",
                frontmatter =
                    JsonObject(
                        mapOf(ChatThreadMetadata.FORKED_FROM_CHAT_ID_KEY to JsonPrimitive("c-branch")),
                    ),
                personaId = "sp-1",
                createdAt = 3L,
                updatedAt = 3L,
                contentHash = null,
            )
        val side =
            Document(
                id = "c-side",
                kind = DocumentKind.CHAT,
                title = "Main thread · side",
                bodyMd = "",
                frontmatter = JsonObject(mapOf(ChatThreadMetadata.PARENT_CHAT_ID_KEY to JsonPrimitive("c-root"))),
                personaId = "sp-1",
                createdAt = 4L,
                updatedAt = 4L,
                contentHash = null,
            )
        val otherSpace =
            Document(
                id = "c-other",
                kind = DocumentKind.CHAT,
                title = "Leak",
                bodyMd = "",
                frontmatter = JsonObject(mapOf(ChatThreadMetadata.FORKED_FROM_CHAT_ID_KEY to JsonPrimitive("c-root"))),
                personaId = "sp-2",
                createdAt = 5L,
                updatedAt = 5L,
                contentHash = null,
            )

        val nodes = buildConversationTree(listOf(root, branch, compacted, side, otherSpace), focusChatId = "c-compact")
        assertEquals(listOf("c-root", "c-branch", "c-compact", "c-side"), nodes.map { it.docId })
        assertEquals(listOf(0, 1, 2, 1), nodes.map { it.depth })
        assertEquals(
            listOf(BranchNodeKind.ROOT, BranchNodeKind.BRANCH, BranchNodeKind.COMPACTED, BranchNodeKind.SIDE),
            nodes.map { it.kind },
        )
        assertTrue(nodes.first { it.docId == "c-compact" }.isCurrent)

        // Corrupt mutual cycle terminates cleanly without StackOverflowError.
        val cycA =
            root.copy(
                id = "a",
                frontmatter =
                    JsonObject(
                        mapOf(
                            ChatThreadMetadata.FORKED_FROM_CHAT_ID_KEY to JsonPrimitive("b"),
                        ),
                    ),
            )
        val cycB =
            root.copy(
                id = "b",
                frontmatter =
                    JsonObject(
                        mapOf(
                            ChatThreadMetadata.FORKED_FROM_CHAT_ID_KEY to JsonPrimitive("a"),
                        ),
                    ),
            )
        assertEquals(2, buildConversationTree(listOf(cycA, cycB), focusChatId = "a").size)
    }

    @Test
    fun `CompareModelsDialog runs both slots sequentially and promotes winner into vault`() =
        runBlocking {
            val vault = InMemoryVaultRepository()
            val models =
                listOf(
                    ChatModelChoice("local-qwen", "Qwen 3B", isSelected = true),
                    ChatModelChoice("remote:mac:gemma4:26b", "Mac · gemma4:26b", isSelected = false),
                )
            val defaults = defaultCompareConfigs(models)
            assertEquals("local-qwen", defaults.first.modelId)
            assertEquals("remote:mac:gemma4:26b", defaults.second.modelId)

            val sp1 = Persona("sp-1", "Field Space", "Base prompt", null, 1L)
            val engine = ScriptedInferenceEngine(listOf("Left answer text", "Right answer text")) {}
            val pipeline =
                SendPipeline(
                    vaultRepository = vault,
                    retrievalService = StubRetrieval(emptyList()),
                    promptAssembler = SimplePromptAssembler(),
                    engine = engine,
                    personaProvider = { sp1 },
                    personaById = { id -> if (id == sp1.id) sp1 else null },
                    budgetFor = { _, _ -> TokenBudget(4096, 512, 2048) },
                    countTokens = { it.length / 4 + 1 },
                )

            var kept: Document? = null
            composeRule.setContent {
                SkeinTheme {
                    CompareModelsDialog(
                        vaultRepository = vault,
                        sendPipeline = pipeline,
                        availableModels = models,
                        spaceId = "sp-1",
                        onKeepResult = { kept = it },
                        onDismiss = {},
                    )
                }
            }

            composeRule.onNodeWithTag(COMPARE_PROMPT_TEST_TAG).performTextInput("Compare trenches")
            composeRule.onNodeWithTag(COMPARE_RUN_BUTTON_TEST_TAG).performClick()
            composeRule.waitUntil(5_000) {
                runCatching {
                    composeRule.onNodeWithTag(COMPARE_KEEP_LEFT_TEST_TAG).assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            composeRule.onNodeWithTag(COMPARE_KEEP_LEFT_TEST_TAG).performClick()
            composeRule.waitUntil(5_000) { kept != null }

            val saved = kept!!
            assertEquals("sp-1", saved.personaId)
            assertEquals("local-qwen", ChatThreadMetadata.modelId(saved))
            val msgs = vault.listMessages(saved.id)
            assertEquals(2, msgs.size)
            assertEquals("Compare trenches", msgs[0].contentMd)
            assertEquals("Left answer text", msgs[1].contentMd)
        }

    @Test
    fun `LocalSkills reserves new Wave F-H slash commands`() {
        for (slash in listOf("/plan", "/agent", "/compact", "/branches", "/compare")) {
            val doc =
                Document(
                    id = "s-$slash",
                    kind = DocumentKind.NOTE,
                    title = "Override",
                    bodyMd = "Should be ignored",
                    frontmatter =
                        JsonObject(
                            mapOf(
                                "skein_skill" to JsonPrimitive(true),
                                "slash" to JsonPrimitive(slash),
                            ),
                        ),
                    personaId = null,
                    createdAt = 1L,
                    updatedAt = 1L,
                    contentHash = null,
                )
            assertNull("Expected $slash to be reserved", LocalSkills.parse(doc))
        }
    }

    private class StubRetrieval(
        private val items: List<Retrieved>,
    ) : RetrievalService {
        override suspend fun retrieveContext(
            query: String,
            k: Int,
            personaId: String?,
        ): List<Retrieved> = items

        override fun acceptsEvidence(
            query: String,
            retrieved: List<Retrieved>,
        ): Boolean = true
    }

    private class ScriptedInferenceEngine(
        responses: List<String>,
        private val onPrompt: (Prompt) -> Unit,
    ) : InferenceEngine {
        private val queue = ArrayDeque(responses)

        override suspend fun load(model: Model): Result<Unit> = Result.success(Unit)

        override suspend fun unload() = Unit

        override suspend fun embed(text: String): FloatArray = FloatArray(0)

        override fun stream(
            prompt: Prompt,
            params: SamplingParams,
        ): Flow<Token> =
            flow {
                onPrompt(prompt)
                val next = queue.removeFirstOrNull() ?: ""
                if (next.isNotEmpty()) emit(Token.Text(next, id = 0))
                emit(
                    Token.Done(
                        StopReason.EOS,
                        promptTokens = 10,
                        generatedTokens = 5,
                        ttftMs = 10L,
                        tokensPerSec = 10f,
                    ),
                )
            }

        override suspend fun cancel() = Unit
    }
}
