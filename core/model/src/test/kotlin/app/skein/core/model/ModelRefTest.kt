// skein-3lal — a local reference must behave exactly like today's `Model`,
// and an engine that does not opt in must refuse a remote one.

package app.skein.core.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRefTest {
    private val model =
        Model(
            id = "local-1",
            name = "Local",
            path = "/models/local-1/model.gguf",
            sha256 = "ab".repeat(32),
            format = ModelFormat.GGUF,
            capabilities = setOf(Capability.TEXT, Capability.VISION),
            sizeBytes = 4_096L,
            contextLength = 8_192,
        )

    private fun remote(
        endpointId: String = "mac-studio",
        remoteModelName: String = "gemma4:26b",
        runsOn: RunsOn = RunsOn.MAC,
        contextLength: Int = 4_096,
    ) = ModelRef.Remote("remote-1", "Gemma on the Mac", endpointId, remoteModelName, runsOn, contextLength)

    /** Records what reaches the original `load(model)`; overrides nothing else. */
    private class RecordingEngine(
        private val result: Result<Unit> = Result.success(Unit),
    ) : InferenceEngine {
        val loaded = mutableListOf<Model>()

        override suspend fun load(model: Model): Result<Unit> {
            loaded += model
            return result
        }

        override fun stream(
            prompt: Prompt,
            params: SamplingParams,
        ): Flow<Token> = emptyFlow()

        override suspend fun embed(text: String): FloatArray = FloatArray(0)

        override suspend fun cancel() = Unit

        override suspend fun unload() = Unit
    }

    @Test
    fun `a local reference mirrors its model and is identified by the file hash`() {
        val ref = ModelRef.LocalFile(model)

        assertEquals(model.id, ref.id)
        assertEquals(model.name, ref.name)
        assertEquals(model.contextLength, ref.contextLength)
        assertEquals(model.capabilities, ref.capabilities)
        assertEquals(RunsOn.PHONE, ref.runsOn)
        assertEquals(model.sha256, ref.identity)
    }

    @Test
    fun `loading a local reference hands the same model to the original load and returns its result`() =
        runBlocking {
            val ok = RecordingEngine()
            assertTrue(ok.load(ModelRef.LocalFile(model)).isSuccess)
            assertEquals(1, ok.loaded.size)
            assertSame(model, ok.loaded.single())

            val failure = InferenceException.HashMismatch(expected = "a", actual = "b")
            val failing = RecordingEngine(Result.failure(failure))
            assertSame(failure, failing.load(ModelRef.LocalFile(model)).exceptionOrNull())
        }

    @Test
    fun `an engine that does not opt in refuses a remote reference without loading anything`() =
        runBlocking {
            for (runsOn in listOf(RunsOn.MAC, RunsOn.CLOUD)) {
                val engine = RecordingEngine()

                val result = engine.load(remote(runsOn = runsOn))

                assertTrue(result.exceptionOrNull() is InferenceException.InvalidModel)
                assertTrue(engine.loaded.isEmpty())
            }
        }

    @Test
    fun `a remote identity is prefixed, distinct per connection and model, and never a file hash`() {
        val a = remote()

        assertEquals("remote:mac:mac-studio:gemma4:26b", a.identity)
        assertFalse(a.identity == remote(runsOn = RunsOn.CLOUD).identity)
        assertTrue(a.identity.startsWith(ModelRef.REMOTE_IDENTITY_PREFIX))
        assertFalse(a.identity == remote(endpointId = "other").identity)
        assertFalse(a.identity == remote(remoteModelName = "gemma4:e2b").identity)
        assertFalse(Regex("[0-9a-fA-F]{64}").matches(a.identity))
    }

    @Test
    fun `a remote reference rejects a phone location and malformed fields`() {
        assertThrows(IllegalArgumentException::class.java) { remote(runsOn = RunsOn.PHONE) }
        assertThrows(IllegalArgumentException::class.java) { remote(endpointId = "") }
        assertThrows(IllegalArgumentException::class.java) { remote(endpointId = "a:b") }
        assertThrows(IllegalArgumentException::class.java) { remote(endpointId = "http://host") }
        assertThrows(IllegalArgumentException::class.java) { remote(remoteModelName = " ") }
        assertThrows(IllegalArgumentException::class.java) { remote(remoteModelName = "https://host/m") }
        assertThrows(IllegalArgumentException::class.java) { remote(remoteModelName = "user:key@host") }
        assertThrows(IllegalArgumentException::class.java) { remote(remoteModelName = "a\nb") }
        assertThrows(IllegalArgumentException::class.java) { remote(remoteModelName = "m".repeat(201)) }
        remote(remoteModelName = "org/model-name:q4")
        assertThrows(IllegalArgumentException::class.java) { remote(contextLength = 0) }
        assertThrows(IllegalArgumentException::class.java) { remote(contextLength = 1) }
        assertThrows(IllegalArgumentException::class.java) { remote(contextLength = 64) }
        assertThrows(IllegalArgumentException::class.java) { remote(contextLength = 128) }
        assertThrows(IllegalArgumentException::class.java) { remote(contextLength = 511) }
        assertEquals(512, remote(contextLength = 512).contextLength)
    }
}
