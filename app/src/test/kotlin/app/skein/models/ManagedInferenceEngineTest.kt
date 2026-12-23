// skein-gg11.22: `warmUp` is the lazy load `stream` performs, exposed so the
// send pipeline can run it before prompt assembly (token counting needs the
// bound service). Pure JVM over `FakeInferenceEngine`.

package app.skein.models

import app.skein.core.model.Capability
import app.skein.core.model.EngineState
import app.skein.core.model.InferenceEngine
import app.skein.core.model.InferenceException
import app.skein.core.model.Model
import app.skein.core.model.ModelFormat
import app.skein.core.model.ModelRef
import app.skein.core.model.Prompt
import app.skein.core.model.RunsOn
import app.skein.core.model.SamplingParams
import app.skein.core.model.Token
import app.skein.testing.FakeInferenceEngine
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test

class ManagedInferenceEngineTest {
    private val model =
        Model(
            id = "qwen-test-000000000000",
            name = "qwen-test",
            path = "/models/qwen-test-000000000000/model.gguf",
            // Not FakeInferenceEngine's BAD_HASH sentinel.
            sha256 = "ab".repeat(32),
            format = ModelFormat.GGUF,
            capabilities = setOf(Capability.TEXT),
            sizeBytes = 4_096L,
            contextLength = 4_096,
            attestationUrl = null,
            companions = emptyMap(),
            importedAt = 0L,
        )

    @Test
    fun `the managed engine refuses a remote model and stays unloaded`() =
        runTest {
            val delegate = FakeInferenceEngine()
            val managed = ManagedInferenceEngine(delegate) { model }
            for (runsOn in listOf(RunsOn.MAC, RunsOn.CLOUD)) {
                val remote = ModelRef.Remote("r", "R", "endpoint", "some-model", runsOn, contextLength = 4_096)

                val result = managed.load(remote)

                assertThat(result.exceptionOrNull()).isInstanceOf(InferenceException.InvalidModel::class.java)
                assertThat(delegate.currentModel).isNull()
                assertThat(managed.status.value.state).isEqualTo(EngineState.UNLOADED)
            }
        }

    @Test
    fun `refusing a remote model leaves the loaded local model and its status untouched`() =
        runTest {
            val delegate = FakeInferenceEngine()
            val managed = ManagedInferenceEngine(delegate) { null }
            managed.load(model).getOrThrow()

            val result = managed.load(ModelRef.Remote("r", "R", "endpoint", "some-model", RunsOn.CLOUD, 4_096))

            assertThat(result.exceptionOrNull()).isInstanceOf(InferenceException.InvalidModel::class.java)
            assertThat(delegate.currentModel).isEqualTo(model)
            assertThat(managed.status.value.modelId).isEqualTo(model.id)
            assertThat(managed.status.value.state).isEqualTo(EngineState.READY)
        }

    @Test
    fun `a local model reference loads exactly as the model does`() =
        runTest {
            val delegate = FakeInferenceEngine()
            val managed = ManagedInferenceEngine(delegate) { null }

            assertThat(managed.load(ModelRef.LocalFile(model)).isSuccess).isTrue()

            assertThat(delegate.currentModel).isEqualTo(model)
            assertThat(managed.status.value.modelId).isEqualTo(model.id)
            assertThat(managed.status.value.state).isEqualTo(EngineState.READY)
        }

    @Test
    fun `load is idempotent when the exact same local model is already READY`() =
        runTest {
            var loads = 0
            val delegate =
                object : InferenceEngine by FakeInferenceEngine() {
                    override suspend fun load(model: Model): Result<Unit> {
                        loads++
                        return Result.success(Unit)
                    }
                }
            val managed = ManagedInferenceEngine(delegate) { null }

            managed.prepareForTurn(model)
            managed.load(ModelRef.LocalFile(model)).getOrThrow()
            managed.load(model).getOrThrow()

            assertThat(loads).isEqualTo(1)
            assertThat(managed.status.value.state).isEqualTo(EngineState.READY)
        }

    @Test
    fun `preparing a Space model replaces the loaded default and survives a default change`() =
        runTest {
            val delegate = FakeInferenceEngine()
            var default = model
            val managed = ManagedInferenceEngine(delegate) { default }
            managed.warmUp()
            val selected = model.copy(id = "space-model", sha256 = "cd".repeat(32))
            managed.prepareForTurn(selected)
            default = model.copy(id = "later-default")
            managed.stream(Prompt(emptyList()), SamplingParams()).toList()
            assertThat(delegate.currentModel).isEqualTo(selected)
            assertThat(managed.status.value.modelId).isEqualTo(selected.id)
        }

    @Test
    fun `failed generation is not reported ready and preparing the same model reloads it`() =
        runTest {
            var loads = 0
            val delegate =
                object : InferenceEngine by FakeInferenceEngine() {
                    override suspend fun load(model: Model): Result<Unit> {
                        loads++
                        return Result.success(Unit)
                    }

                    override fun stream(
                        prompt: Prompt,
                        params: SamplingParams,
                    ): Flow<Token> =
                        flow {
                            throw InferenceException.ModelNotLoaded()
                        }
                }
            val managed = ManagedInferenceEngine(delegate) { model }
            managed.prepareForTurn(model)
            runCatching { managed.stream(Prompt(emptyList()), SamplingParams()).toList() }
            assertThat(managed.status.value.state).isEqualTo(EngineState.ERROR)
            managed.prepareForTurn(model)
            assertThat(loads).isEqualTo(2)
            assertThat(managed.status.value.state).isEqualTo(EngineState.READY)
        }

    @Test
    fun `closing during load clears state immediately and rejects a late successful load`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val delegate =
                object : InferenceEngine by FakeInferenceEngine() {
                    override suspend fun load(model: Model): Result<Unit> {
                        entered.complete(Unit)
                        release.await()
                        return Result.success(Unit)
                    }
                }
            var defaultReads = 0
            val managed =
                ManagedInferenceEngine(delegate) {
                    defaultReads++
                    model
                }
            val loading = async { managed.load(model) }
            entered.await()
            managed.closeSession()
            assertThat(managed.status.value.state).isEqualTo(EngineState.UNLOADED)
            release.complete(Unit)
            assertThat(loading.await().exceptionOrNull()).isInstanceOf(InferenceException.SessionLocked::class.java)
            assertThat(managed.status.value.state).isEqualTo(EngineState.UNLOADED)
            assertThat(
                runCatching {
                    managed.warmUp()
                }.exceptionOrNull(),
            ).isInstanceOf(InferenceException.SessionLocked::class.java)
            assertThat(defaultReads).isEqualTo(0)
        }

    @Test
    fun `warmUp loads the default when nothing is loaded and is then a no-op`() =
        runTest {
            val delegate = FakeInferenceEngine()
            val managed = ManagedInferenceEngine(delegate) { model }
            assertThat(managed.status.value.state).isEqualTo(EngineState.UNLOADED)

            managed.warmUp()

            assertThat(delegate.currentModel).isEqualTo(model)
            assertThat(managed.status.value).isEqualTo(
                app.skein.core.model
                    .ModelStatus(model.id, EngineState.READY),
            )

            managed.warmUp()

            assertThat(managed.status.value.state).isEqualTo(EngineState.READY)
        }

    @Test
    fun `warmUp without a default is ModelNotLoaded, exactly like a send would be`() =
        runTest {
            val managed = ManagedInferenceEngine(FakeInferenceEngine()) { null }

            assertThrows(InferenceException.ModelNotLoaded::class.java) {
                kotlinx.coroutines.runBlocking { managed.warmUp() }
            }
            assertThat(managed.status.value.state).isEqualTo(EngineState.UNLOADED)
        }
}
