package app.skein.models

import app.skein.core.model.InferenceEngine
import app.skein.core.model.Model
import app.skein.core.model.ModelRef
import app.skein.core.model.Prompt
import app.skein.core.model.SamplingParams
import app.skein.core.model.Token
import kotlinx.coroutines.flow.Flow

/**
 * Routes turns cleanly between the on-device [local] engine and an edition-supplied
 * [remote] engine based on the last successfully loaded [ModelRef].
 *
 * Strictly enforces both `load(Model)` and `load(ModelRef)` without ever falling
 * back between local and remote on failure.
 */
internal class RoutingInferenceEngine(
    private val local: InferenceEngine,
    private val remote: InferenceEngine,
) : InferenceEngine {
    @Volatile
    private var activeRemote: Boolean = false

    override suspend fun load(model: Model): Result<Unit> = load(ModelRef.LocalFile(model))

    override suspend fun load(ref: ModelRef): Result<Unit> =
        when (ref) {
            is ModelRef.LocalFile ->
                local.load(ref).onSuccess {
                    activeRemote = false
                }
            is ModelRef.Remote ->
                remote.load(ref).onSuccess {
                    activeRemote = true
                }
        }

    override fun stream(
        prompt: Prompt,
        params: SamplingParams,
    ): Flow<Token> = if (activeRemote) remote.stream(prompt, params) else local.stream(prompt, params)

    override suspend fun embed(text: String): FloatArray = local.embed(text)

    override suspend fun cancel() {
        if (activeRemote) {
            remote.cancel()
        } else {
            local.cancel()
        }
    }

    override suspend fun unload() {
        activeRemote = false
        remote.unload()
        local.unload()
    }
}
