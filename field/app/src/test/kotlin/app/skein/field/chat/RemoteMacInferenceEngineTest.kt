package app.skein.field.chat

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
}
