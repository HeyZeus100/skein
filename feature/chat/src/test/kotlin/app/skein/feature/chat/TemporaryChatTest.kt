package app.skein.feature.chat

import app.skein.core.model.Model
import app.skein.core.model.ModelFormat
import app.skein.core.model.Role
import app.skein.core.model.TimelineFilter
import app.skein.core.model.TokenBudget
import app.skein.core.rag.prompt.PromptAssemblerImpl
import app.skein.testing.FakeInferenceEngine
import app.skein.testing.FakeRetrievalService
import app.skein.testing.InMemoryVaultRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TemporaryChatTest {
    private val testModel =
        Model(
            id = "m1",
            name = "Test",
            path = "/tmp/test.gguf",
            sha256 = "abc",
            format = ModelFormat.GGUF,
            capabilities = emptySet(),
            sizeBytes = 100L,
        )

    @Test
    fun `temporary chat streams replies with zero vault persistence and wipes cleanly on clear and close`() =
        runBlocking {
            val repo = InMemoryVaultRepository()
            val engine = FakeInferenceEngine(script = mapOf("User: Secret question" to listOf("Ephemeral ", "answer.")))
            engine.load(testModel)
            val pipeline =
                SendPipeline(
                    vaultRepository = repo,
                    retrievalService = FakeRetrievalService(),
                    promptAssembler = PromptAssemblerImpl(),
                    engine = engine,
                    personaProvider = { null },
                    budgetFor = { reserve, _ -> TokenBudget(4096, reserve, 1024) },
                    countTokens = { it.length / 4 + 1 },
                )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val controller = TemporaryChatController(pipeline, scope)

            controller.send("Secret question", spaceId = null)
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline &&
                (controller.state.value.isGenerating || controller.state.value.messages.size < 2)
            ) {
                delay(20L)
            }

            val state = controller.state.value
            assertFalse(state.isGenerating)
            assertEquals(2, state.messages.size)
            assertEquals(Role.USER, state.messages[0].role)
            assertEquals("Secret question", state.messages[0].displayText)
            assertEquals(Role.ASSISTANT, state.messages[1].role)
            assertEquals("Ephemeral answer.", state.messages[1].displayText)

            // Vault MUST remain completely untouched (zero documents persisted).
            val docs = repo.observeTimeline(TimelineFilter(), limit = 50).first()
            assertTrue("Temporary chat must not persist any document", docs.isEmpty())

            // Clear wipes all in-memory messages.
            controller.clear()
            assertTrue(
                controller.state.value.messages
                    .isEmpty(),
            )

            // Close (lock) wipes all state and rejects subsequent sends.
            controller.close()
            controller.send("After lock", spaceId = null)
            assertTrue(
                controller.state.value.messages
                    .isEmpty(),
            )
            scope.cancel()
        }
}
