// skein-6as (E6.I8). State holder for `ChatScreen` — deliberately a plain
// `@Stable` class, not an `androidx.lifecycle.ViewModel`, matching
// `SettingsViewModel` in `:feature:settings`; its entry owns its lifetime.
package app.skein.feature.chat

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.skein.core.model.DocId
import app.skein.core.model.DocumentKind
import app.skein.core.model.ImportService
import app.skein.core.model.InferenceException
import app.skein.core.model.Message
import app.skein.core.model.PersonaId
import app.skein.core.model.Role
import app.skein.core.model.SkeinLog
import app.skein.core.model.VaultRepository
import app.skein.core.rag.chat.Segment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.InputStream

/** One retrieved item's chip-relevant projection — enough to open a preview and show its excerpt. */
public data class ChatCitation(
    val marker: Int,
    val docId: DocId,
    val label: String,
    val excerpt: String,
)

/** One message as the UI renders it — [displayText] has any [INTERRUPTED_MARKER] stripped. */
public data class ChatMessageUi(
    val id: String,
    val role: Role,
    val displayText: String,
    val interrupted: Boolean,
    val citations: Map<Int, ChatCitation>,
    val createdAt: Long,
)

/**
 * 📎 attach's import (also the landing's): routes by MIME type to the right
 * [ImportService] entry point and returns the `[[title]]` to insert.
 */
internal suspend fun importAttachment(
    service: ImportService,
    displayName: String,
    mimeType: String,
    input: InputStream,
    personaId: PersonaId?,
): String {
    when {
        mimeType == "application/pdf" -> service.importPdf(displayName, input, personaId)
        mimeType.startsWith("image/") -> service.importImage(displayName, mimeType, input, personaId)
        else -> service.importText(displayName, mimeType, input, personaId)
    }
    return "[[$displayName]]"
}

/** Error banner state (spec §8.4: `ServiceDied` -> "model process restarted, retry"). */
private const val CHAT_VM_TAG = "ChatViewModel"

public enum class ChatBanner {
    NONE,
    SERVICE_DIED,
    CONTEXT_FULL,
    REQUEST_TOO_LARGE,
    MODEL_CHANGED,
    ENGINE_ERROR,
    NO_ANSWER_SAVED,
}

/**
 * State holder for [ChatScreen]. Owns nothing [SendPipeline] doesn't already
 * own — this class only projects [VaultRepository.observeMessages] and
 * [SendPipeline]'s streaming/outcome state into Compose state (via
 * [turnState] — see `ChatTurnState.kt`), and forwards UI gestures
 * (send/cancel/retry/citation tap/attach) to [sendPipeline] /
 * [onOpenSource] / [importService].
 *
 * @param onOpenSource opens a cited document (the shell's opened source,
 *   ADAPTIVE_LAYOUT_SPEC.md §8.2 `ChatSourceKey`).
 * @param importService nullable so a host that hasn't wired attachment
 *   import yet still renders a working chat screen (📎 disabled).
 */
@Stable
public class ChatViewModel(
    private val chatDocId: DocId,
    private val vaultRepository: VaultRepository,
    private val sendPipeline: SendPipeline,
    private val onOpenSource: (DocId) -> Unit,
    private val scope: CoroutineScope,
    private val importService: ImportService? = null,
    private val controller: ChatTurnController? = null,
) {
    var messages: List<ChatMessageUi> by mutableStateOf(emptyList())
        private set

    /**
     * The most recent (or in-flight) turn's state — owner scope addition.
     * `null` until the first [send] this session; the sent user bubble's
     * own [SentMessageState] and the streaming assistant bubble both derive
     * from this single source of truth.
     */
    var turnState: ChatTurnState? by mutableStateOf(null)
        private set

    val isGenerating: Boolean
        get() =
            turnState.let {
                it is ChatTurnState.Queued ||
                    it is ChatTurnState.Thinking ||
                    it is ChatTurnState.Streaming
            }

    var streamingCitations: Map<Int, ChatCitation> by mutableStateOf(emptyMap())
        private set

    var queuedFollowUps: List<QueuedFollowUp> by mutableStateOf(emptyList())
        private set

    var latestActivitySteps: List<TurnActivityStep> by mutableStateOf(emptyList())
        private set

    private var localFollowUpSeq: Long = 0L

    val banner: ChatBanner
        get() {
            if (controller != null &&
                unansweredUserId != null &&
                (turnState == null || turnState is ChatTurnState.Interrupted || turnState is ChatTurnState.Done)
            ) {
                return ChatBanner.NO_ANSWER_SAVED
            }
            val failed = turnState as? ChatTurnState.Failed ?: return ChatBanner.NONE
            return when (failed.exception) {
                is InferenceException.ServiceDied -> ChatBanner.SERVICE_DIED
                is InferenceException.ContextFull -> ChatBanner.CONTEXT_FULL
                is InferenceException.TransactionTooLarge -> ChatBanner.REQUEST_TOO_LARGE
                is InferenceException.ModelChanged -> ChatBanner.MODEL_CHANGED
                else -> ChatBanner.ENGINE_ERROR
            }
        }

    /** An unchanged oversized request cannot succeed on retry. The composer remains editable. */
    val canRetry: Boolean
        get() =
            (
                if (controller ==
                    null
                ) {
                    lastFailedText != null
                } else {
                    retryUserId != null &&
                        !isGenerating &&
                        (turnState is ChatTurnState.Failed || unansweredUserId != null)
                }
            ) &&
                banner != ChatBanner.CONTEXT_FULL &&
                banner != ChatBanner.REQUEST_TOO_LARGE

    private var expandedCitations: Set<Pair<String, Int>> by mutableStateOf(emptySet())
    private var tappedOnce: Set<Pair<String, Int>> = emptySet()
    private var lastFailedText: String? = null
    private var unansweredUserId: String? by mutableStateOf(null)
    private var controllerUserId: String? by mutableStateOf(null)
    private val retryUserId: String? get() = controllerUserId ?: unansweredUserId

    private val jobs: MutableList<Job> = mutableListOf()

    private val removeCloseListener = controller?.observeClose(::clearPrivateState)

    init {
        jobs +=
            scope.launch {
                vaultRepository.observeMessages(chatDocId).collect { list ->
                    // `List.map`'s `transform` isn't a suspend-typed lambda
                    // parameter, so a suspend `toUi` (it does a
                    // `VaultRepository.getDocument` lookup per citation)
                    // can't be passed as a callable reference to it — a
                    // plain loop instead.
                    val projected = ArrayList<ChatMessageUi>(list.size)
                    for (message in list) projected += toUi(message)
                    val publish = {
                        messages = projected
                        unansweredUserId = list.lastOrNull()?.takeIf { it.role == Role.USER }?.id
                    }
                    if (controller == null) publish() else controller.publishView(publish)
                }
            }
        if (controller != null) {
            jobs +=
                scope.launch {
                    controller.state(chatDocId).collect { state ->
                        controller.publishView {
                            turnState = state.turn
                            streamingCitations = state.citations
                            controllerUserId = state.userMessageId
                            queuedFollowUps = state.queuedFollowUps
                            state.outcome?.let { latestActivitySteps = it.activitySteps }
                            lastFailedText = null
                        }
                    }
                }
        }
    }

    /** Cancels UI observers only. A session-owned generation continues after navigation. */
    public fun dispose() {
        jobs.forEach(Job::cancel)
        jobs.clear()
        removeCloseListener?.invoke()
        clearPrivateState()
    }

    private fun clearPrivateState() {
        jobs.forEach(Job::cancel)
        messages = emptyList()
        turnState = null
        streamingCitations = emptyMap()
        queuedFollowUps = emptyList()
        latestActivitySteps = emptyList()
        lastFailedText = null
        unansweredUserId = null
        controllerUserId = null
        expandedCitations = emptySet()
        tappedOnce = emptySet()
    }

    /** True once [messageId]/[marker] has been tapped more than once — the "second tap expands the excerpt" rule. */
    public fun isExcerptExpanded(
        messageId: String,
        marker: Int,
    ): Boolean = (messageId to marker) in expandedCitations

    private suspend fun toUi(message: Message): ChatMessageUi {
        val displayText = stripInterruptedMarker(message.contentMd)
        val interrupted = displayText != message.contentMd
        val citations =
            message.citations?.retrieved?.associateBy({ it.marker }) { citation ->
                val title = vaultRepository.getDocument(citation.documentId)?.title
                ChatCitation(
                    marker = citation.marker,
                    docId = citation.documentId,
                    label = title ?: citation.excerpt.take(EXCERPT_LABEL_LENGTH),
                    excerpt = citation.excerpt,
                )
            } ?: emptyMap()
        return ChatMessageUi(
            id = message.id,
            role = message.role,
            displayText = displayText,
            interrupted = interrupted,
            citations = citations,
            createdAt = message.createdAt,
        )
    }

    /** Bottom bar ⏎ send (also used by [retry]). No-op while a generation is already running. */
    public fun send(text: String) {
        if (text.isBlank() || isGenerating) return
        if (controller != null) {
            enqueueControlled(text, null)
            return
        }
        lastFailedText = null
        streamingCitations = emptyMap()
        turnState = ChatTurnState.Queued
        val startedAtNanos = System.nanoTime()

        val tickerJob =
            scope.launch {
                while (isActive) {
                    delay(THINKING_TICK_MS)
                    if (turnState !is ChatTurnState.Thinking) break
                    turnState = ChatTurnState.Thinking(elapsedMs(startedAtNanos))
                }
            }

        scope.launch {
            turnState = ChatTurnState.Thinking(elapsedMs(startedAtNanos))
            val builder = StringBuilder()
            try {
                sendPipeline.send(chatDocId, text).collect { segment ->
                    when (segment) {
                        is Segment.Text -> {
                            builder.append(segment.text)
                            turnState = ChatTurnState.Streaming(builder.toString())
                        }
                        is Segment.Citation -> {
                            streamingCitations =
                                streamingCitations +
                                (
                                    segment.marker to
                                        ChatCitation(
                                            marker = segment.marker,
                                            docId = segment.retrieved.docId,
                                            label = segment.retrieved.docTitle,
                                            excerpt = segment.retrieved.text,
                                        )
                                )
                            if (turnState !is ChatTurnState.Streaming) {
                                turnState =
                                    ChatTurnState.Streaming(builder.toString())
                            }
                        }
                    }
                }
                val outcome = sendPipeline.lastOutcome.value
                if (outcome?.chatDocId == chatDocId) {
                    latestActivitySteps = outcome.activitySteps
                }
                val wasInterrupted = outcome?.interrupted == true
                turnState =
                    if (wasInterrupted) {
                        ChatTurnState.Interrupted(builder.toString())
                    } else {
                        ChatTurnState.Done
                    }
                if (!wasInterrupted && queuedFollowUps.isNotEmpty()) {
                    val next = queuedFollowUps.first()
                    queuedFollowUps = queuedFollowUps.drop(1)
                    send(next.text)
                }
            } catch (e: InferenceException) {
                // Kind only, never the prompt (spec §9). The Fold's first
                // send failed with nothing at all in logcat, which is why
                // this line exists.
                SkeinLog.w(CHAT_VM_TAG, "send failed: ${e.javaClass.simpleName}")
                turnState = ChatTurnState.Failed(e)
                lastFailedText = text
            } finally {
                tickerJob.cancel()
                streamingCitations = emptyMap()
            }
        }
    }

    /** Queues a follow-up while streaming (or sends immediately if the chat is idle). */
    public fun queueFollowUp(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (!isGenerating) {
            send(trimmed)
            return
        }
        if (controller != null) {
            controller.queueFollowUp(chatDocId, trimmed)
        } else if (queuedFollowUps.size < MAX_LOCAL_QUEUED_FOLLOW_UPS) {
            queuedFollowUps = queuedFollowUps + QueuedFollowUp(id = "local-${++localFollowUpSeq}", text = trimmed)
        }
    }

    /** Removes a pending follow-up from the queue. */
    public fun cancelQueuedFollowUp(id: String) {
        if (controller != null) {
            controller.cancelQueuedFollowUp(chatDocId, id)
        } else {
            queuedFollowUps = queuedFollowUps.filterNot { it.id == id }
        }
    }

    /** Sends a queued follow-up immediately once the chat is no longer generating (e.g., after Stop). */
    public fun sendQueuedFollowUpNow(id: String) {
        if (isGenerating) return
        val item = queuedFollowUps.firstOrNull { it.id == id } ?: return
        cancelQueuedFollowUp(id)
        send(item.text)
    }

    /** Cancel button while generating (spec §8.4). Forwards to [SendPipeline.cancel]; does not touch [messages]. */
    public fun cancel() {
        if (controller != null) {
            controller.stop(chatDocId)
        } else {
            scope.launch { sendPipeline.cancel(chatDocId) }
        }
    }

    /** The draft remains visible until the session controller's atomic send acknowledges this version. */
    public fun enqueueControlled(
        text: String,
        version: Long?,
    ) {
        val turns = controller ?: return send(text)
        if (text.isBlank() || isGenerating) return
        val admission = turns.enqueue(chatDocId, text, version)
        scope.launch {
            try {
                admission.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                controller.publishView {
                    turnState =
                        ChatTurnState.Failed(e as? InferenceException ?: InferenceException.Internal())
                }
            }
        }
    }

    /** Error banner's retry action — re-sends the exact prompt that failed. */
    public fun retry() {
        if (!canRetry) return
        if (controller != null) {
            val userId = retryUserId ?: return
            val retry = controller.retry(chatDocId, userId)
            scope.launch {
                try {
                    retry.await()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    controller.publishView {
                        turnState =
                            ChatTurnState.Failed(e as? InferenceException ?: InferenceException.Internal())
                    }
                }
            }
        } else {
            val text = lastFailedText ?: return
            send(text)
        }
    }

    /**
     * A citation chip tap (spec §8.4). First tap opens the source as a
     * preview tab; a second tap on the same chip additionally expands its
     * inline excerpt (both AC-required behaviours).
     */
    public fun onCitationTap(
        messageId: String,
        citation: ChatCitation,
    ) {
        onOpenSource(citation.docId)
        val key = messageId to citation.marker
        expandedCitations =
            if (key in tappedOnce) {
                expandedCitations + key
            } else {
                tappedOnce = tappedOnce + key
                expandedCitations
            }
    }

    /**
     * 📎 attach: caller already resolved [displayName]/[mimeType]/[input] from
     * a SAF `OpenDocument` result. Routes to the right [ImportService] entry
     * point and returns the `[[attachment title]]` wikilink text to insert
     * into the composer — `null` when no [importService] was wired.
     */
    public suspend fun attach(
        displayName: String,
        mimeType: String,
        input: InputStream,
    ): String? {
        val service = importService ?: return null
        // Import into the chat's owning Space, not whichever Space the drawer
        // selected since this conversation opened. Resolve once before import.
        val chat = requireNotNull(vaultRepository.getDocument(chatDocId)) { "Chat no longer exists" }
        require(chat.kind == DocumentKind.CHAT)
        return importAttachment(service, displayName, mimeType, input, chat.personaId)
    }

    private fun elapsedMs(startedAtNanos: Long): Long = (System.nanoTime() - startedAtNanos) / NANOS_PER_MILLI

    private companion object {
        const val EXCERPT_LABEL_LENGTH = 40
        const val THINKING_TICK_MS = 200L
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_LOCAL_QUEUED_FOLLOW_UPS = 5
    }
}
