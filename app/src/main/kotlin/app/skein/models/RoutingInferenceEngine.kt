package app.skein.models

import app.skein.core.model.InferenceEngine
import app.skein.core.model.InferenceException
import app.skein.core.model.Model
import app.skein.core.model.ModelRef
import app.skein.core.model.Prompt
import app.skein.core.model.SamplingParams
import app.skein.core.model.Token
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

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
    private enum class Route {
        NONE,
        LOCAL,
        REMOTE,
    }

    @Volatile
    private var activeRoute: Route = Route.NONE

    override suspend fun load(model: Model): Result<Unit> = load(ModelRef.LocalFile(model))

    override suspend fun load(ref: ModelRef): Result<Unit> =
        when (ref) {
            is ModelRef.LocalFile ->
                local
                    .load(ref)
                    .onSuccess { activeRoute = Route.LOCAL }
                    .onFailure { activeRoute = Route.NONE }
            is ModelRef.Remote ->
                remote
                    .load(ref)
                    .onSuccess { activeRoute = Route.REMOTE }
                    .onFailure { activeRoute = Route.NONE }
        }

    override fun stream(
        prompt: Prompt,
        params: SamplingParams,
    ): Flow<Token> =
        when (activeRoute) {
            Route.REMOTE -> remote.stream(prompt, params)
            Route.LOCAL -> local.stream(prompt, params)
            Route.NONE -> flow { throw InferenceException.ModelNotLoaded() }
        }

    override suspend fun embed(text: String): FloatArray = local.embed(text)

    override suspend fun cancel() {
        runCatching { remote.cancel() }
        runCatching { local.cancel() }
    }

    override suspend fun unload() {
        activeRoute = Route.NONE
        runCatching { remote.unload() }
        runCatching { local.unload() }
    }
}
