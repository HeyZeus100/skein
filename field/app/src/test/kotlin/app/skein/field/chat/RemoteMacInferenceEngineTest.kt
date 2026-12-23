package app.skein.field.chat

import app.skein.core.markdown.MarkdownAst
import app.skein.core.model.ChatMessage
import app.skein.core.model.InferenceException
import app.skein.core.model.Model
import app.skein.core.model.ModelFormat
import app.skein.core.model.ModelRef
import app.skein.core.model.Prompt
import app.skein.core.model.Role
import app.skein.core.model.RunsOn
import app.skein.core.model.SamplingParams
import app.skein.core.model.StopReason
import app.skein.core.model.Token
import app.skein.field.extrawork.ApprovedExtraWork
import app.skein.field.net.ChatOutcome
import app.skein.field.net.MacEndpoint
import app.skein.field.net.OllamaMessage
import app.skein.field.net.OllamaRole
import app.skein.field.net.RemoteChatClient
import app.skein.models.RoutingInferenceEngine
import app.skein.testing.FakeInferenceEngine
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RemoteMacInferenceEngineTest {
    private val endpoint = MacEndpoint.parse("https://mac.tail.ts.net:8443", "gemma4:26b").getOrThrow()
    private val macRef = FieldMacChatBackend.toRemoteRef(endpoint)
    private val localModel =
        Model(
            id = "local-qwen",
            name = "Qwen 3B",
            path = "/tmp/qwen.gguf",
            sha256 = "abc123",
            format = ModelFormat.GGUF,
            capabilities = emptySet(),
            sizeBytes = 1024L,
        )

    @Test
    fun `Mac engine refuses local and cloud models and streams multi-turn chat when loaded`() =
        runTest {
            val captured = mutableListOf<List<OllamaMessage>>()
            val engine =
                RemoteMacInferenceEngine(
                    endpointProvider = { endpoint },
                    clientFactory = {
                        RemoteChatClient { messages, _, _, _ ->
                            captured += messages
                            ChatOutcome.Success("Mac answer [1]", promptTokens = 30, generatedTokens = 12)
                        }
                    },
                )

            assertTrue(engine.load(localModel).isFailure)
            val cloudRef =
                ModelRef.Remote(
                    id = "cloud:foo",
                    name = "Cloud",
                    endpointId = "cloud",
                    remoteModelName = "foo",
                    runsOn = RunsOn.CLOUD,
                    contextLength = 8192,
                )
            assertTrue(engine.load(cloudRef).isFailure)

            assertTrue(engine.load(macRef).isSuccess)
            val tokens =
                engine
                    .stream(
                        Prompt(
                            messages =
                                listOf(
                                    ChatMessage(Role.SYSTEM, "Use vault notes."),
                                    ChatMessage(Role.USER, "Hello"),
                                    ChatMessage(Role.ASSISTANT, "Hi"),
                                    ChatMessage(Role.USER, "Next?"),
                                ),
                            expectedModelSha256 = macRef.identity,
                        ),
                        SamplingParams(temperature = 0.4f, maxTokens = 256),
                    ).toList()

            assertEquals(2, tokens.size)
            assertEquals(Token.Text("Mac answer [1]", 0), tokens[0])
            val done = tokens[1] as Token.Done
            assertEquals(StopReason.EOS, done.reason)
            assertEquals(30, done.promptTokens)
            assertEquals(12, done.generatedTokens)
            assertEquals(
                listOf(OllamaRole.SYSTEM, OllamaRole.USER, OllamaRole.ASSISTANT, OllamaRole.USER),
                captured.single().map { it.role },
            )
        }

    @Test
    fun `unreachable Mac fails explicitly without falling back to local engine`() =
        runTest {
            val localEngine =
                FakeInferenceEngine(
                    script =
                        mapOf(
                            "local turn" to listOf("local-should-not-run"),
                            "back to local" to listOf("local-should-not-run"),
                        ),
                )
            val macEngine =
                RemoteMacInferenceEngine(
                    endpointProvider = { endpoint },
                    clientFactory = {
                        RemoteChatClient { _, _, _, _ ->
                            ChatOutcome.Unreachable("the connection timed out")
                        }
                    },
                )
            val router = RoutingInferenceEngine(local = localEngine, remote = macEngine)

            // Turn 1: local on-device model.
            assertTrue(router.load(ModelRef.LocalFile(localModel)).isSuccess)
            val localText =
                router
                    .stream(Prompt(listOf(ChatMessage(Role.USER, "local turn"))), SamplingParams())
                    .toList()
                    .filterIsInstance<Token.Text>()
                    .joinToString("") { it.text }
            assertEquals("local-should-not-run", localText)

            // Turn 2: switch mid-thread to Mac while Mac is asleep -> must fail, never answer locally.
            assertTrue(router.load(macRef).isSuccess)
            try {
                router
                    .stream(Prompt(listOf(ChatMessage(Role.USER, "mac turn"))), SamplingParams())
                    .toList()
                fail("Expected InferenceException when Mac is unreachable")
            } catch (e: InferenceException.Internal) {
                assertTrue("Expected clear Mac failure wording", e.message.orEmpty().contains("Mac"))
            }

            // Turn 3: switch back to local -> works cleanly again.
            assertTrue(router.load(ModelRef.LocalFile(localModel)).isSuccess)
            val localAgain =
                router
                    .stream(Prompt(listOf(ChatMessage(Role.USER, "back to local"))), SamplingParams())
                    .toList()
                    .filterIsInstance<Token.Text>()
                    .joinToString("") { it.text }
            assertEquals("local-should-not-run", localAgain)
        }

    @Test
    fun `Mac engine emits incremental streaming deltas live and rejects work after close`() =
        runTest {
            val streamingClient =
                object : RemoteChatClient {
                    override suspend fun chat(
                        messages: List<OllamaMessage>,
                        temperature: Float,
                        maxTokens: Int,
                        contextTokens: Int,
                    ): ChatOutcome = error("should stream instead")

                    override suspend fun chatStream(
                        messages: List<OllamaMessage>,
                        temperature: Float,
                        maxTokens: Int,
                        contextTokens: Int,
                        onToken: suspend (String) -> Unit,
                    ): ChatOutcome {
                        onToken("Live ")
                        onToken("token ")
                        onToken("stream.")
                        return ChatOutcome.Success("Live token stream.", promptTokens = 12, generatedTokens = 3)
                    }
                }
            val engine =
                RemoteMacInferenceEngine(
                    endpointProvider = { endpoint },
                    clientFactory = { streamingClient },
                )
            assertTrue(engine.load(macRef).isSuccess)
            val tokens =
                engine
                    .stream(
                        Prompt(listOf(ChatMessage(Role.USER, "Hello")), expectedModelSha256 = macRef.identity),
                        SamplingParams(),
                    ).toList()

            val texts = tokens.filterIsInstance<Token.Text>()
            assertEquals(listOf("Live ", "token ", "stream."), texts.map { it.text })
            assertEquals(listOf(0, 1, 2), texts.map { it.id })
            val done = tokens.last() as Token.Done
            assertEquals(StopReason.EOS, done.reason)
            assertEquals(12, done.promptTokens)
            assertEquals(3, done.generatedTokens)

            // Closing engine on vault lock refuses future loads with SessionLocked.
            engine.close()
            val afterClose = engine.load(macRef)
            assertTrue(afterClose.exceptionOrNull() is InferenceException.SessionLocked)
        }

    @Test
    fun `measureGatewayPrompt throws TransactionTooLarge above 64 messages or 240 KiB payload`() {
        val overMessages =
            Prompt(
                messages = List(65) { i -> ChatMessage(if (i % 2 == 0) Role.USER else Role.ASSISTANT, "hi") },
            )
        try {
            FieldMacChatBackend.measureGatewayPrompt(macRef, overMessages)
            fail("Expected TransactionTooLarge for >64 messages")
        } catch (_: InferenceException.TransactionTooLarge) {
            // Expected so ExactPromptAssembler trims history automatically.
        }

        val overBytes =
            Prompt(
                messages = listOf(ChatMessage(Role.USER, "a".repeat(250 * 1024))),
            )
        try {
            FieldMacChatBackend.measureGatewayPrompt(macRef, overBytes)
            fail("Expected TransactionTooLarge for >240 KiB payload")
        } catch (_: InferenceException.TransactionTooLarge) {
            // Expected.
        }

        val fits =
            FieldMacChatBackend.measureGatewayPrompt(
                macRef,
                Prompt(listOf(ChatMessage(Role.USER, "Short note"))),
            )
        assertEquals(macRef.identity, fits.modelSha256)
        assertTrue(fits.promptTokens > 0)
    }

    @Test
    fun `RoutingInferenceEngine clears route on failed load and never falls back to prior engine`() =
        runTest {
            val localEngine = FakeInferenceEngine(script = mapOf("hi" to listOf("local")))
            val failingMac =
                RemoteMacInferenceEngine(
                    endpointProvider = { null },
                )
            val router = RoutingInferenceEngine(local = localEngine, remote = failingMac)
            assertTrue(router.load(ModelRef.LocalFile(localModel)).isSuccess)
            // Switching to unconfigured Mac fails; router must clear route so stream cannot fall back to local.
            assertTrue(router.load(macRef).isFailure)
            try {
                router.stream(Prompt(listOf(ChatMessage(Role.USER, "hi"))), SamplingParams()).toList()
                fail("Expected ModelNotLoaded after failed switch")
            } catch (_: InferenceException.ModelNotLoaded) {
                // Expected.
            }
        }

    @Test
    fun `ApprovedExtraWork wikilink escaping yields zero WikiLink nodes in Skein MarkdownAst`() {
        val record =
            ApprovedExtraWork(
                note = "See [[Secret Note]] and [[Spec#Section|Alias]] plus [[[Triple]]].",
                writtenOn = "2026-12-23",
                requestedBy = "[[Owner]]",
                approvedBy = null,
                relayedBy = null,
                requestedDate = null,
                location = "[[Room 4]]",
                amountUsd = 500.0,
                laborHours = null,
                change = "Move [[Door]]",
                quotes = mapOf("change" to "See [[Secret Note]]"),
                edited = emptySet(),
                modelLabel = "gemma4:26b on your Mac",
                approvedOn = "2026-12-23",
            )
        val control = MarkdownAst.parse("See [[Secret Note]]")
        assertTrue("Control must parse a real WikiLink", "WikiLink(" in control.toString())
        val doc = MarkdownAst.parse(record.toMarkdown())
        assertTrue(
            "Saved Extra Work record must parse with zero live wikilinks",
            "WikiLink(" !in doc.toString(),
        )
    }
}
