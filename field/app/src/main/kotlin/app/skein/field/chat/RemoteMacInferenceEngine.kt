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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Skein Field's Mac-backed [InferenceEngine].
 *
 * Accepts only [ModelRef.Remote] models with [RunsOn.MAC] matching the user's
 * configured [MacEndpoint]. Refuses local GGUF models and cloud models, never
 * falls back to another host or local engine, streams tokens incrementally as
 * NDJSON chunks arrive from the Mac gateway, and contains no direct network
 * APIs (all HTTP/TLS stays inside `:field:net`).
 */
internal class RemoteMacInferenceEngine(
    private val endpointProvider: () -> MacEndpoint?,
    private val clientFactory: (MacEndpoint) -> RemoteChatClient = ::OllamaChatClient,
) : InferenceEngine {
    @Volatile
    private var loaded: Pair<ModelRef.Remote, MacEndpoint>? = null

    private val closed = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val activeRequestJob = AtomicReference<Job?>(null)

    fun isBusy(): Boolean = activeRequestJob.get()?.isActive == true

    /** Synchronous lock-path teardown: cancels in-flight HTTP request and locks this session's engine. */
    fun close() {
        closed.set(true)
        cancelRequested.set(true)
        loaded = null
        activeRequestJob.getAndSet(null)?.cancel()
    }

    override suspend fun load(model: Model): Result<Unit> =
        Result.failure(InferenceException.InvalidModel("local files are not handled by the Mac engine"))

    override suspend fun load(ref: ModelRef): Result<Unit> {
        if (closed.get()) {
            return Result.failure(InferenceException.SessionLocked())
        }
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
        channelFlow {
            if (closed.get()) throw InferenceException.SessionLocked()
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
            val firstTokenMs = AtomicLong(-1L)
            var nextTokenIndex = 0
            var outcome: ChatOutcome? = null
            cancelRequested.set(false)

            val requestJob =
                launch(start = CoroutineStart.LAZY) {
                    outcome =
                        client.chatStream(
                            messages = wireMessages,
                            temperature = params.temperature,
                            maxTokens = params.maxTokens,
                            contextTokens = ref.contextLength,
                        ) { delta ->
                            if (delta.isNotEmpty()) {
                                firstTokenMs.compareAndSet(-1L, elapsedMillis(startedNanos))
                                send(Token.Text(delta, nextTokenIndex++))
                            }
                        }
                }
            activeRequestJob.set(requestJob)
            if (closed.get()) {
                activeRequestJob.compareAndSet(requestJob, null)
                requestJob.cancel()
                throw InferenceException.SessionLocked()
            }
            try {
                requestJob.start()
                requestJob.join()
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive || closed.get()) {
                    throw cancelled
                }
            } finally {
                activeRequestJob.compareAndSet(requestJob, null)
            }

            if (closed.get()) throw InferenceException.SessionLocked()
            if (cancelRequested.getAndSet(false) || outcome == null) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("stream collector cancelled")
                }
                send(
                    Token.Done(
                        reason = StopReason.CANCELLED,
                        promptTokens = 0,
                        generatedTokens = nextTokenIndex,
                        ttftMs = firstTokenMs.get().takeIf { it >= 0L } ?: elapsedMillis(startedNanos),
                        tokensPerSec = 0f,
                    ),
                )
                return@channelFlow
            }

            when (val result = requireNotNull(outcome)) {
                is ChatOutcome.Success -> {
                    val elapsedMs = elapsedMillis(startedNanos).coerceAtLeast(1L)
                    val ttft = firstTokenMs.get().takeIf { it >= 0L } ?: elapsedMs
                    val genCount = if (result.generatedTokens > 0) result.generatedTokens else nextTokenIndex
                    val tps =
                        if (genCount > 0) {
                            genCount * 1000f / elapsedMs.toFloat()
                        } else {
                            0f
                        }
                    send(
                        Token.Done(
                            reason = StopReason.EOS,
                            promptTokens = result.promptTokens,
                            generatedTokens = genCount,
                            ttftMs = ttft,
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
        cancelRequested.set(true)
        activeRequestJob.getAndSet(null)?.cancel()
    }

    override suspend fun unload() {
        cancel()
        loaded = null
    }

    private fun elapsedMillis(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / 1_000_000L
}
