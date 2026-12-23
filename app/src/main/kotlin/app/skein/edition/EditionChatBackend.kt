package app.skein.edition

import app.skein.core.model.InferenceEngine
import app.skein.core.model.ModelId
import app.skein.core.model.ModelRef
import app.skein.core.model.Prompt
import app.skein.core.model.PromptMeasurement
import app.skein.core.model.SamplingParams
import app.skein.feature.chat.ChatModelChoice
import kotlinx.coroutines.flow.StateFlow

/**
 * Edition-provided remote chat backend (used by Skein Field for Mac-backed
 * inference over Tailscale). Private Skein's edition returns `null` so no
 * remote model is ever offered, selected, or reached.
 */
internal interface EditionChatBackend {
    /** Live list of remote models offered alongside on-device models in the composer picker. */
    val extraModels: StateFlow<List<ChatModelChoice>>

    /** Resolves an edition-owned [modelId] to its [ModelRef.Remote], or `null` for local/unknown ids. */
    fun resolveRemoteModel(modelId: ModelId): ModelRef.Remote?

    /** Default remote model to offer when no on-device model is imported yet, or `null` if unconfigured. */
    fun defaultRemoteModel(): ModelRef.Remote?

    /** Inference engine that executes turns targeting [ModelRef.Remote] models owned by this edition. */
    val remoteEngine: InferenceEngine

    /** Measures a prompt for a remote model without touching the local on-device engine. */
    fun measureRemotePrompt(
        ref: ModelRef.Remote,
        prompt: Prompt,
        params: SamplingParams,
    ): PromptMeasurement

    /** Estimates token count for a remote model's context-budget calculation. */
    fun countRemoteTokens(text: String): Int

    /** True while an in-flight remote chat request has not yet finished disconnecting. */
    fun isBusy(): Boolean = false

    /** Synchronous session teardown on vault lock: cancels in-flight requests, unloads, and cancels internal scopes. */
    fun close() {}
}
