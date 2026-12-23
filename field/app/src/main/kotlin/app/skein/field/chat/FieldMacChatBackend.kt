package app.skein.field.chat

import android.content.Context
import app.skein.core.model.Capability
import app.skein.core.model.InferenceEngine
import app.skein.core.model.ModelId
import app.skein.core.model.ModelRef
import app.skein.core.model.Prompt
import app.skein.core.model.PromptMeasurement
import app.skein.core.model.RunsOn
import app.skein.core.model.SamplingParams
import app.skein.edition.EditionChatBackend
import app.skein.feature.chat.ChatModelChoice
import app.skein.field.card.MacEndpointStore
import app.skein.field.net.MacEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Skein Field's [EditionChatBackend]: exposes the configured Mac gateway
 * model (`Mac · <model>`) inside the in-composer model picker and routes
 * chat turns explicitly targeting it to [RemoteMacInferenceEngine].
 */
internal class FieldMacChatBackend(
    context: Context,
    private val store: MacEndpointStore = MacEndpointStore(context),
) : EditionChatBackend {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val extraModels: StateFlow<List<ChatModelChoice>> =
        store
            .observe()
            .map { endpoint -> endpoint?.let { listOf(toModelChoice(it)) }.orEmpty() }
            .stateIn(
                scope = scope,
                started = SharingStarted.Eagerly,
                initialValue = store.load()?.let { listOf(toModelChoice(it)) }.orEmpty(),
            )

    override val remoteEngine: InferenceEngine = RemoteMacInferenceEngine(endpointProvider = store::load)

    override fun resolveRemoteModel(modelId: ModelId): ModelRef.Remote? {
        val endpoint = store.load() ?: return null
        return if (modelId == modelIdFor(endpoint)) toRemoteRef(endpoint) else null
    }

    override fun defaultRemoteModel(): ModelRef.Remote? = store.load()?.let(::toRemoteRef)

    override fun measureRemotePrompt(
        ref: ModelRef.Remote,
        prompt: Prompt,
        params: SamplingParams,
    ): PromptMeasurement {
        val estimated =
            prompt.messages.sumOf { msg ->
                countRemoteTokens(msg.content) + PER_MESSAGE_OVERHEAD_TOKENS
            } + PROMPT_OVERHEAD_TOKENS
        return PromptMeasurement(
            promptTokens = estimated,
            contextLength = ref.contextLength,
            modelSha256 = ref.identity,
        )
    }

    override fun countRemoteTokens(text: String): Int = if (text.isEmpty()) 0 else (text.length / CHARS_PER_TOKEN) + 1

    internal companion object {
        const val MAC_MODEL_ID_PREFIX: String = "mac:"
        const val MAC_CONTEXT_TOKENS: Int = 8_192
        private const val CHARS_PER_TOKEN = 4
        private const val PER_MESSAGE_OVERHEAD_TOKENS = 8
        private const val PROMPT_OVERHEAD_TOKENS = 16

        fun modelIdFor(endpoint: MacEndpoint): ModelId = "$MAC_MODEL_ID_PREFIX${endpoint.model}"

        fun displayNameFor(endpoint: MacEndpoint): String = "Mac · ${endpoint.model}"

        fun toModelChoice(endpoint: MacEndpoint): ChatModelChoice =
            ChatModelChoice(
                id = modelIdFor(endpoint),
                displayName = displayNameFor(endpoint),
                isSelected = false,
                isLoaded = true,
            )

        fun toRemoteRef(endpoint: MacEndpoint): ModelRef.Remote =
            ModelRef.Remote(
                id = modelIdFor(endpoint),
                name = displayNameFor(endpoint),
                endpointId = "mac",
                remoteModelName = endpoint.model,
                runsOn = RunsOn.MAC,
                contextLength = MAC_CONTEXT_TOKENS,
                capabilities = setOf(Capability.TEXT),
            )
    }
}
