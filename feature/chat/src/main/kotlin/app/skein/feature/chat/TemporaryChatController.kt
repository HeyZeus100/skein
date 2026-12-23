package app.skein.feature.chat

import app.skein.core.model.AnswerScope
import app.skein.core.model.InferenceException
import app.skein.core.model.Message
import app.skein.core.model.ModelId
import app.skein.core.model.PersonaId
import app.skein.core.model.Retrieved
import app.skein.core.model.Role
import app.skein.core.model.StopReason
import app.skein.core.rag.chat.Segment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** In-memory UI state for an incognito/temporary chat (skein-4v3c). Never persisted. */
public data class TemporaryChatState(
    val messages: List<ChatMessageUi> = emptyList(),
    val streamingText: String = "",
    val isGenerating: Boolean = false,
    val knowledgeEnabled: Boolean = false,
    val selectedModelId: ModelId? = null,
    val error: String? = null,
    val activitySteps: List<TurnActivityStep> = emptyList(),
)

/**
 * Session-owned, zero-persistence controller for Temporary Chats / Incognito Mode
 * (`skein-4v3c`). Holds transcript solely in memory, never writes to SQLite or
 * `SessionDraftStore`, cancels in-flight generation and wipes all memory on lock
 * (`freezeAndClear`) or explicit user clear/close.
 */
public class TemporaryChatController(
    private val pipeline: SendPipeline,
    parentScope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val monitor = Any()
    private val _state = MutableStateFlow(TemporaryChatState())
    public val state: StateFlow<TemporaryChatState> = _state.asStateFlow()

    private val history = mutableListOf<Message>()
    private var activeJob: Job? = null
    private var nextMsgSeq = 0L
    private var closed = false

    public fun hasActiveTurn(): Boolean = synchronized(monitor) { !closed && activeJob?.isActive == true }

    public fun setKnowledgeEnabled(enabled: Boolean) {
        synchronized(monitor) {
            if (closed) return
            _state.update { it.copy(knowledgeEnabled = enabled) }
        }
    }

    public fun setModelId(modelId: ModelId?) {
        synchronized(monitor) {
            if (closed) return
            _state.update { it.copy(selectedModelId = modelId) }
        }
    }

    public fun send(
        text: String,
        spaceId: PersonaId?,
    ) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        val priorSnapshot: List<Message>
        val answerScope: AnswerScope
        val modelId: ModelId?
        synchronized(monitor) {
            if (closed || activeJob?.isActive == true) return
            val now = clock()
            val userId = "temp-user-${++nextMsgSeq}"
            priorSnapshot = history.toList()
            history +=
                Message(
                    id = userId,
                    chatDocId = EPHEMERAL_DOC_ID,
                    role = Role.USER,
                    contentMd = cleaned,
                    modelId = null,
                    retrievedChunks = emptyList(),
                    citations = null,
                    createdAt = now,
                )
            val current = _state.value
            answerScope = if (current.knowledgeEnabled) AnswerScope.KNOWLEDGE else AnswerScope.GENERAL
            modelId = current.selectedModelId
            _state.value =
                current.copy(
                    messages =
                        current.messages +
                            ChatMessageUi(
                                id = userId,
                                role = Role.USER,
                                displayText = cleaned,
                                interrupted = false,
                                citations = emptyMap(),
                                createdAt = now,
                            ),
                    streamingText = "",
                    isGenerating = true,
                    error = null,
                    activitySteps = emptyList(),
                )
        }

        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val buf = StringBuilder()
                var retrievedMap: Map<Int, Retrieved> = emptyMap()
                var steps: List<TurnActivityStep> = emptyList()
                var stopReason = StopReason.EOS
                try {
                    pipeline
                        .runEphemeral(
                            priorHistory = priorSnapshot,
                            text = cleaned,
                            spaceId = spaceId,
                            answerScope = answerScope,
                            modelId = modelId,
                            ownerId = EPHEMERAL_DOC_ID,
                            onActivity = { steps = it },
                            onCitations = { retrievedMap = it },
                            onDone = { stopReason = it },
                        ).collect { seg ->
                            when (seg) {
                                is Segment.Text -> {
                                    buf.append(seg.text)
                                    synchronized(monitor) {
                                        if (!closed) _state.update { it.copy(streamingText = buf.toString()) }
                                    }
                                }
                                is Segment.Citation -> {
                                    buf.append("[${seg.marker}]")
                                    synchronized(monitor) {
                                        if (!closed) _state.update { it.copy(streamingText = buf.toString()) }
                                    }
                                }
                            }
                        }
                    val finalText = buf.toString()
                    synchronized(monitor) {
                        if (closed) return@synchronized
                        val now = clock()
                        val updatedMessages =
                            if (finalText.isNotBlank()) {
                                val assistantId = "temp-assistant-${++nextMsgSeq}"
                                history +=
                                    Message(
                                        id = assistantId,
                                        chatDocId = EPHEMERAL_DOC_ID,
                                        role = Role.ASSISTANT,
                                        contentMd = finalText,
                                        modelId = modelId,
                                        retrievedChunks = emptyList(),
                                        citations = null,
                                        createdAt = now,
                                    )
                                val uiCitations =
                                    retrievedMap.mapValues { (num, item) ->
                                        ChatCitation(
                                            marker = num,
                                            docId = item.docId,
                                            label = item.docTitle,
                                            excerpt = item.text,
                                        )
                                    }
                                _state.value.messages +
                                    ChatMessageUi(
                                        id = assistantId,
                                        role = Role.ASSISTANT,
                                        displayText = finalText,
                                        interrupted = stopReason == StopReason.CANCELLED,
                                        citations = uiCitations,
                                        createdAt = now,
                                    )
                            } else {
                                _state.value.messages
                            }
                        _state.value =
                            _state.value.copy(
                                messages = updatedMessages,
                                streamingText = "",
                                isGenerating = false,
                                activitySteps = steps,
                            )
                    }
                } catch (cancelled: CancellationException) {
                    val partial = buf.toString()
                    synchronized(monitor) {
                        if (!closed) {
                            val updatedMessages =
                                if (partial.isNotBlank()) {
                                    val assistantId = "temp-assistant-${++nextMsgSeq}"
                                    val now = clock()
                                    history +=
                                        Message(
                                            id = assistantId,
                                            chatDocId = EPHEMERAL_DOC_ID,
                                            role = Role.ASSISTANT,
                                            contentMd = partial,
                                            modelId = modelId,
                                            retrievedChunks = emptyList(),
                                            citations = null,
                                            createdAt = now,
                                        )
                                    _state.value.messages +
                                        ChatMessageUi(
                                            id = assistantId,
                                            role = Role.ASSISTANT,
                                            displayText = partial,
                                            interrupted = true,
                                            citations = emptyMap(),
                                            createdAt = now,
                                        )
                                } else {
                                    _state.value.messages
                                }
                            _state.value =
                                _state.value.copy(
                                    messages = updatedMessages,
                                    streamingText = "",
                                    isGenerating = false,
                                )
                        }
                    }
                    throw cancelled
                } catch (e: InferenceException) {
                    val banner =
                        when (e) {
                            is InferenceException.ContextFull -> CONTEXT_FULL_BANNER_TEXT
                            is InferenceException.ModelChanged -> MODEL_CHANGED_BANNER_TEXT
                            is InferenceException.ServiceDied -> SERVICE_DIED_BANNER_TEXT
                            is InferenceException.TransactionTooLarge -> REQUEST_TOO_LARGE_BANNER_TEXT
                            else -> ENGINE_ERROR_BANNER_TEXT
                        }
                    synchronized(monitor) {
                        if (!closed) {
                            _state.value =
                                _state.value.copy(
                                    streamingText = "",
                                    isGenerating = false,
                                    error = banner,
                                )
                        }
                    }
                } finally {
                    val selfJob = coroutineContext[Job]
                    synchronized(monitor) {
                        if (activeJob === selfJob) activeJob = null
                    }
                }
            }
        synchronized(monitor) {
            if (closed) {
                job.cancel()
                return
            }
            activeJob = job
        }
        job.start()
    }

    public fun stop() {
        val job = synchronized(monitor) { activeJob }
        job?.cancel()
        scope.launch { runCatching { pipeline.cancelEphemeral(EPHEMERAL_DOC_ID) } }
    }

    /** Clears all in-memory messages and cancels any active generation immediately. */
    public fun clear() {
        val job =
            synchronized(monitor) {
                history.clear()
                _state.value =
                    TemporaryChatState(
                        knowledgeEnabled = _state.value.knowledgeEnabled,
                        selectedModelId = _state.value.selectedModelId,
                    )
                activeJob.also { activeJob = null }
            }
        job?.cancel()
        scope.launch { runCatching { pipeline.cancelEphemeral(EPHEMERAL_DOC_ID) } }
    }

    /** Called synchronously on vault HIGH lock or session close: wipes all memory without any disk flush. */
    public fun close() {
        val job =
            synchronized(monitor) {
                closed = true
                history.clear()
                _state.value = TemporaryChatState()
                activeJob.also { activeJob = null }
            }
        job?.cancel()
        scope.cancel()
    }

    private companion object {
        const val EPHEMERAL_DOC_ID = "ephemeral-temp-chat"
    }
}
