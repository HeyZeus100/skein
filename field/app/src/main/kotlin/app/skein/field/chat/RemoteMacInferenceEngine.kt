package app.skein.field.chat

import app.skein.core.model.InferenceEngine
import app.skein.core.model.InferenceException
import app.skein.core.model.Model
import app.skein.core.model.ModelRef
import app.skein.core.model.Prompt
import app.skein.core.model.Role
import app.skein.core.model.RunsOn
import app.skein.core.model.SamplingParams
import app.skein.core.model.StopReason
import app.skein.core.model.Token
import app.skein.field.net.ChatOutcome
import app.skein.field.net.MacEndpoint
import app.skein.field.net.OllamaChatClient
import app.skein.field.net.OllamaMessage
import app.skein.field.net.OllamaRole
import app.skein.field.net.RemoteChatClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Skein Field's Mac-backed [InferenceEngine].
 *
 * Accepts only [ModelRef.Remote] models with [RunsOn.MAC] matching the user's
 * configured [MacEndpoint]. Refuses local GGUF models and cloud models, never
 * falls back to another host or local engine, and contains no direct network
 * APIs (all HTTP/TLS stays inside `:field:net`).
 */
internal class RemoteMacInferenceEngine(
    private val endpointProvider: () -> MacEndpoint?,
    private val clientFactory: (MacEndpoint) -> RemoteChatClient = ::OllamaChatClient,
) : InferenceEngine {
    @Volatile
    private var loaded: Pair<ModelRef.Remote, MacEndpoint>? = null

    private val activeRequestJob = AtomicReference<Job?>(null)

    override suspend fun load(model: Model): Result<Unit> =
        Result.failure(InferenceException.InvalidModel("local files are not handled by the Mac engine"))

    override suspend fun load(ref: ModelRef): Result<Unit> {
        if (ref !is ModelRef.Remote) {
            return Result.failure(InferenceException.InvalidModel("local files are not handled by the Mac engine"))
        }
        if (ref.runsOn != RunsOn.MAC) {
            return Result.failure(InferenceException.InvalidModel("only Mac models are supported"))
        }
        val endpoint =
            endpointProvider()
                ?: return Result.failure(InferenceException.ModelNotLoaded())
        if (endpoint.model != ref.remoteModelName) {
            return Result.failure(InferenceException.ModelChanged())
        }
        loaded = ref to endpoint
        return Result.success(Unit)
    }

    override fun stream(
        prompt: Prompt,
        params: SamplingParams,
    ): Flow<Token> =
        flow {
            val (ref, endpoint) = loaded ?: throw InferenceException.ModelNotLoaded()
            val liveEndpoint = endpointProvider()
            if (liveEndpoint == null || liveEndpoint != endpoint) {
                throw InferenceException.ModelChanged()
            }
            if (prompt.expectedModelSha256 != null && prompt.expectedModelSha256 != ref.identity) {
                throw InferenceException.ModelChanged()
            }
            val wireMessages =
                prompt.messages.map { msg ->
                    OllamaMessage(
                        role =
                            when (msg.role) {
                                Role.SYSTEM -> OllamaRole.SYSTEM
                                Role.USER -> OllamaRole.USER
                                Role.ASSISTANT -> OllamaRole.ASSISTANT
                            },
                        content = msg.content,
                    )
                }
            if (wireMessages.isEmpty()) {
                throw InferenceException.InvalidModel("prompt has no messages")
            }

            val client = clientFactory(endpoint)
            val startedNanos = System.nanoTime()
            var outcome: ChatOutcome? = null
            try {
                coroutineScope {
                    val job =
                        launch {
                            outcome =
                                client.chat(
                                    messages = wireMessages,
                                    temperature = params.temperature,
                                    maxTokens = params.maxTokens,
                                    contextTokens = ref.contextLength,
                                )
                        }
                    activeRequestJob.set(job)
                    try {
                        job.join()
                    } finally {
                        activeRequestJob.compareAndSet(job, null)
                    }
                }
            } catch (_: CancellationException) {
                emit(
                    Token.Done(
                        reason = StopReason.CANCELLED,
                        promptTokens = 0,
                        generatedTokens = 0,
                        ttftMs = elapsedMillis(startedNanos),
                        tokensPerSec = 0f,
                    ),
                )
                return@flow
            }

            val result = outcome
            if (result == null) {
                emit(
                    Token.Done(
                        reason = StopReason.CANCELLED,
                        promptTokens = 0,
                        generatedTokens = 0,
                        ttftMs = elapsedMillis(startedNanos),
                        tokensPerSec = 0f,
                    ),
                )
                return@flow
            }
            when (result) {
                is ChatOutcome.Success -> {
                    val elapsedMs = elapsedMillis(startedNanos).coerceAtLeast(1L)
                    if (result.content.isNotEmpty()) {
                        emit(Token.Text(result.content, 0))
                    }
                    val tps =
                        if (result.generatedTokens > 0) {
                            result.generatedTokens * 1000f / elapsedMs.toFloat()
                        } else {
                            0f
                        }
                    emit(
                        Token.Done(
                            reason = StopReason.EOS,
                            promptTokens = result.promptTokens,
                            generatedTokens = result.generatedTokens,
                            ttftMs = elapsedMs,
                            tokensPerSec = tps,
                        ),
                    )
                }
                is ChatOutcome.Unreachable ->
                    throw InferenceException.Internal("couldn't reach your Mac (${result.reason})")
                is ChatOutcome.Refused ->
                    throw InferenceException.Internal("Mac gateway refused the request (HTTP ${result.httpStatus})")
                is ChatOutcome.Malformed ->
                    throw InferenceException.Internal("unexpected reply from your Mac (${result.reason})")
            }
        }

    override suspend fun embed(text: String): FloatArray =
        throw InferenceException.InvalidModel("embeddings run on-device only")

    override suspend fun cancel() {
        activeRequestJob.getAndSet(null)?.cancel()
    }

    override suspend fun unload() {
        cancel()
        loaded = null
    }

    private fun elapsedMillis(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / 1_000_000L
}
