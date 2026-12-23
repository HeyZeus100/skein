// skein-6as (E6.I8). The chat send flow, extracted to one non-Compose class
// per `docs/design/NORTH_STAR_REVIEW.md` §3.3 (SEAM NOW): "retrieve ->
// budget -> assemble -> stream -> parse -> persist", constructor-injected,
// so `skein-6sd`'s `InlineAiRunner` and `skein-2cd`'s sheet can call it with
// a different prompt/persona instead of reimplementing the chain. The
// Composable (`ChatViewModel`) only collects [send]'s `Flow<Segment>` and
// renders.
//
// Every collaborator is typed as a `core/model` interface or a plain Kotlin
// function type — spec seam §3.4 / the bead's hard rule: this file (and this
// module) must never import `:core:inference` or `:core:ipc`, and no
// signature here may name `LlamaCppEngine` or `IInferenceService`.
// `ContextBudget` lives in `:core:inference`, out of reach for that reason,
// so its two methods are taken as injected function types ([countTokens],
// [budgetFor]) that the app wires in `skein-whg8` — see the class doc below
// for exactly what a real `ContextBudget` plugs in as.
//
// Production chat uses ChatTurnController: USER admission and immutable
// preferences precede the session queue, execution is scoped to that USER,
// and the shared TurnFinalizer acknowledges one assistant commit. The legacy
// send facade remains for direct callers. Exact formatted budget failures
// are typed ContextFull before streaming; LENGTH means the answer limit.
package app.skein.feature.chat

import app.skein.core.model.AnswerPolicy
import app.skein.core.model.AnswerScope
import app.skein.core.model.AssembledPrompt
import app.skein.core.model.ContextualRetrievalService
import app.skein.core.model.DocId
import app.skein.core.model.DocumentKind
import app.skein.core.model.IndexStore
import app.skein.core.model.InferenceEngine
import app.skein.core.model.InferenceException
import app.skein.core.model.Message
import app.skein.core.model.ModelId
import app.skein.core.model.NewMessage
import app.skein.core.model.Persona
import app.skein.core.model.PersonaId
import app.skein.core.model.Prompt
import app.skein.core.model.PromptAssembler
import app.skein.core.model.PromptMeasurement
import app.skein.core.model.RetrievalService
import app.skein.core.model.Retrieved
import app.skein.core.model.Role
import app.skein.core.model.SamplingParams
import app.skein.core.model.StopReason
import app.skein.core.model.Token
import app.skein.core.model.TokenBudget
import app.skein.core.model.VaultRepository
import app.skein.core.rag.chat.CitationParser
import app.skein.core.rag.chat.Segment
import app.skein.core.rag.prompt.ExactPromptAssembler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * How many [Retrieved] items a turn asks for — design spec §7.3's send flow
 * ("`RetrievalService.retrieveContext(query, 8, persona)`"), pinned as a
 * literal by the spec, not a tuning knob this class exposes.
 */
private const val RETRIEVAL_K = 8

/**
 * Suffix appended to a cancelled turn's persisted `contentMd` so a reload
 * can tell an interrupted turn from a normal one without a dedicated
 * `messages` column (`NewMessage` has none — see [NewMessage.contentMd]).
 * Kept out of band from the live streaming bubble (only applied at persist
 * time): the UI drives its own "interrupted" badge from [TurnOutcome], not
 * by scanning rendered text for this string. HTML-comment-shaped so it
 * renders as nothing extra if a caller ever forgets to strip it.
 */
internal const val NO_KNOWLEDGE_EVIDENCE =
    "I couldn't find enough evidence in Knowledge to answer that. " +
        "Add a relevant note or turn Knowledge off to ask from general knowledge."

internal const val INTERRUPTED_MARKER = "\n\n<!-- skein:interrupted stopReason=CANCELLED -->"

/** Strips [INTERRUPTED_MARKER] back off, for the reload path. */
internal fun stripInterruptedMarker(contentMd: String): String = contentMd.removeSuffix(INTERRUPTED_MARKER)

/** True when an assistant reply contains a structured block awaiting user action (edit diff, plan, or question). */
internal fun containsPendingApprovalBlock(text: String): Boolean =
    splitRichBlocks(text).any {
        it is RichBlock.NoteEdit || it is RichBlock.Plan || it is RichBlock.Question
    }

/**
 * One finished (or aborted, or failed) turn's metadata — everything the UI
 * needs that isn't itself a [Segment]: the [Retrieved] offer for the
 * context panel (spec §8.4, "the last turn"), whether the turn was
 * interrupted, and the persisted assistant [Message] (null when the turn
 * produced no content at all — POCKETPAL_RECON.md PP-64's "an empty turn
 * leaves no ghost row", realized here as "never call `appendMessage`",
 * since the locked `VaultRepository` contract has no delete-message method
 * to un-persist one after the fact).
 */
public data class TurnOutcome(
    val chatDocId: DocId,
    val userQuery: String,
    val stopReason: StopReason,
    val interrupted: Boolean,
    val retrieved: List<Retrieved>,
    val assembled: AssembledPrompt,
    val assistantMessage: Message?,
    val answerScope: AnswerScope = AnswerScope.KNOWLEDGE,
    val generationSkipped: Boolean = false,
    val persona: Persona? = null,
    val modelId: ModelId? = null,
    val activitySteps: List<TurnActivityStep> = emptyList(),
)

/**
 * The chat send flow (design spec §7.3 / §8.4, `docs/design/NORTH_STAR_REVIEW.md`
 * §3.3): persist USER -> retrieve -> budget -> assemble -> stream -> parse
 * citations -> persist ASSISTANT, as one non-Compose, constructor-injected
 * class every caller (`ChatViewModel`, and later `InlineAiRunner`/the
 * command-palette sheet) shares instead of reimplementing.
 *
 * ## B-3 (POCKETPAL_RECON.md §8.1, landed inside this bead)
 *
 * - **Bounded cancel latency (PP-61).** [send]'s token loop only ever does
 *   cheap, synchronous work per [Token.Text] (append to a buffer, run
 *   [CitationParser.push]); it never awaits the slow, rate-limited part
 *   (handing [Segment]s to the collector) from that loop. Coalesced
 *   flushing runs on its own coroutine (a 30 ms ticker) so a slow UI
 *   collector applying backpressure never delays the next iteration of the
 *   loop that is — on every iteration — available to observe the engine
 *   having stopped. [cancel] delegates to [InferenceEngine.cancel]. The
 *   session controller schedules it without blocking HIGH and caps LOW's
 *   engine wait at 150 ms, independently of the persistence transaction.
 * - **App-side coalescing at ~30 ms (PP-63).** [coalesceInterval] batches
 *   [Segment]s emitted to the collector rather than emitting one per token.
 * - **Interrupted-turn contract (PP-64).** A turn whose stream ends with
 *   `StopReason.CANCELLED` and has non-blank text is persisted with
 *   [INTERRUPTED_MARKER] appended (see [TurnOutcome.interrupted]); a turn
 *   with no content at all is never persisted (no ghost row). A turn that
 *   fails with an [app.skein.core.model.InferenceException] mid-stream
 *   persists nothing either (design spec's "rollback empty turn" branch) —
 *   the exception propagates out of [send] for the caller's error banner.
 * - **Context-full as a typed signal (PP-66/PP-67).** Exact fitting throws
 *   `InferenceException.ContextFull`; `StopReason.LENGTH` remains the normal
 *   answer limit. Neither is inferred from exception text.
 *
 * @param personaProvider resolves the default Space for legacy unassigned chats.
 * @param personaById resolves an explicitly owned chat's Space. Missing owners fail before writing a turn.
 * @param prepareModel prepares the model chosen for that Space snapshot before retrieval and token counting.
 * @param budgetFor mirrors `core.inference.ContextBudget.computeBudget`'s
 *   signature exactly (`suspend fun computeBudget(reserveForAnswer: Int,
 *   systemPrompt: String): TokenBudget`) so the app can wire a method
 *   reference directly: `budgetFor = contextBudget::computeBudget`.
 * @param countTokens mirrors `PromptAssembler.assemble`'s own
 *   `countTokens: (String) -> Int` parameter — synchronous by that locked
 *   contract. The real `ContextBudget.countTokens` is `suspend`; the app
 *   must bridge that gap (e.g. a pre-warmed cache, or a bounded blocking
 *   call) when it wires this — see the hand-back note to `skein-whg8`.
 * @param samplingParams supplies the params for both the budget's
 *   `reserveForAnswer` (`SamplingParams.maxTokens`) and the actual
 *   `engine.stream` call, evaluated once per [send] call so the caller can
 *   change persona-level sampling overrides between turns (`E6.I10`).
 */
public class SendPipeline(
    private val vaultRepository: VaultRepository,
    private val retrievalService: RetrievalService,
    private val promptAssembler: PromptAssembler,
    private val engine: InferenceEngine,
    private val personaProvider: suspend () -> Persona?,
    private val budgetFor: suspend (reserveForAnswer: Int, systemPrompt: String) -> TokenBudget,
    private val countTokens: (String) -> Int,
    private val samplingParams: () -> SamplingParams = { SamplingParams() },
    private val coalesceInterval: Duration = COALESCE_INTERVAL_DEFAULT,
    /**
     * Runs before the prompt is assembled, so that [countTokens] finds a
     * loaded model. The real engine's token counter needs the bound
     * `:inference` service, but the model was only loaded lazily by
     * `engine.stream`, which runs AFTER assembly — so on the Fold every
     * first send died in [countTokens] with `ModelNotLoaded` before anything
     * bound (skein-gg11.22). Production uses [prepareModel]; this fallback is retained for test and legacy callers.
     */
    private val warmUp: suspend () -> Unit = {},
    private val personaById: (suspend (PersonaId) -> Persona?)? = null,
    /** Captures and prepares the model for this immutable Space snapshot. */
    private val prepareModel: (suspend (Persona?) -> ModelId?)? = null,
    /** Production exact measurement. Null is retained for pure test/legacy assemblers only. */
    private val measurePrompt: (suspend (Prompt, SamplingParams) -> PromptMeasurement)? = null,
    /** Snapshot the selected model without loading it while another chat is active. */
    private val selectModel: (suspend (Persona?) -> TurnModelSelection)? = null,
    /** Optional per-chat model resolution (chat override -> Space default -> global default). */
    private val selectModelForChat: (suspend (Persona?, ModelId?) -> TurnModelSelection)? = null,
    /** Optional index store for Space-scoped backlink lookups inside Agent mode's read-only vault tools. */
    private val indexStore: IndexStore? = null,
) {
    private val turnGate = Mutex()
    private val followUpContext = ChatFollowUpContext()

    @Volatile private var activeChatId: DocId? = null

    @Volatile private var activeEphemeralOwnerId: String? = null

    @Volatile private var preparationCancelled = false
    private val _lastOutcome = MutableStateFlow<TurnOutcome?>(null)
    private val outcomeMonitor = Any()
    private val deletedDocuments = mutableSetOf<DocId>()

    /** The most recently finished turn's metadata — the context panel's "last turn" (spec §8.4). */
    public val lastOutcome: StateFlow<TurnOutcome?> = _lastOutcome.asStateFlow()

    /** True while an ephemeral run (Compare, Compact, Inline AI) owns the inference gate. */
    public fun hasActiveEphemeral(): Boolean = activeEphemeralOwnerId != null

    /**
     * Forwards to [InferenceEngine.cancel]. Deliberately does not touch the
     * [Flow] [send] returns — cancelling only stops generation; the
     * in-flight [send] call keeps running so it can flush, parse and
     * persist the partial turn (see the class doc's B-3 note).
     */
    public suspend fun cancel(chatDocId: DocId? = null) {
        if (chatDocId == null || activeChatId == chatDocId) {
            preparationCancelled = true
            engine.cancel()
        }
    }

    /** Cancels an active ephemeral run ONLY if [ownerId] currently owns it (never interrupts unrelated chat turns). */
    public suspend fun cancelEphemeral(ownerId: String) {
        if (activeEphemeralOwnerId == ownerId) {
            preparationCancelled = true
            engine.cancel()
        }
    }

    /** Cancels any active ephemeral run (used on vault lock freeze; leaves persisted chats to ChatTurnController). */
    public suspend fun cancelAllEphemeral() {
        if (activeEphemeralOwnerId != null) {
            preparationCancelled = true
            engine.cancel()
        }
    }

    /** Resolves the immutable Space/model snapshot before the durable USER write. Joins the caller's transaction. */
    public suspend fun admit(
        chatDocId: DocId,
        text: String,
    ): PreparedChatTurn {
        var admitted: PreparedChatTurn? = null
        vaultRepository.transaction {
            val config = capture(chatDocId)
            if (config.needsApproval) {
                val updated = config.frontmatter.toMutableMap()
                updated.remove(ChatThreadMetadata.NEEDS_APPROVAL_KEY)
                vaultRepository.updateFrontmatter(chatDocId, JsonObject(updated))
            }
            val user = vaultRepository.appendMessage(chatDocId, NewMessage(role = Role.USER, contentMd = text))
            admitted =
                PreparedChatTurn(
                    user = user,
                    persona = config.persona,
                    answerScope = config.scope,
                    params = config.params,
                    selectedModel = config.model,
                    interactionMode = config.interactionMode,
                )
        }
        return requireNotNull(admitted)
    }

    /** Re-executes a durable user row, without appending a duplicate USER after failure/unlock. */
    public suspend fun resume(
        chatDocId: DocId,
        userMessageId: String,
    ): PreparedChatTurn {
        val user =
            vaultRepository.listMessages(chatDocId).lastOrNull()?.takeIf {
                it.id == userMessageId &&
                    it.role == Role.USER
            }
                ?: throw IllegalStateException("The unanswered message is unavailable")
        val config = capture(chatDocId)
        return PreparedChatTurn(
            user = user,
            persona = config.persona,
            answerScope = config.scope,
            params = config.params,
            selectedModel = config.model,
            interactionMode = config.interactionMode,
        )
    }

    private class AdmissionConfig(
        val persona: Persona?,
        val scope: AnswerScope,
        val params: SamplingParams,
        val model: TurnModelSelection?,
        val interactionMode: ChatInteractionMode,
        val needsApproval: Boolean,
        val frontmatter: JsonObject,
    )

    private suspend fun capture(chatDocId: DocId): AdmissionConfig {
        val chat = requireNotNull(vaultRepository.getDocument(chatDocId)) { "Chat no longer exists" }
        val ownerId = chat.personaId
        val persona =
            if (ownerId == null) {
                personaProvider()
            } else {
                requireNotNull(
                    personaById?.invoke(ownerId) ?: personaProvider()?.takeIf { it.id == ownerId },
                ) { "The chat's Space is unavailable" }
            }
        val chatModelId = ChatThreadMetadata.modelId(chat)
        return AdmissionConfig(
            persona = persona,
            scope = if (ChatKnowledge.enabled(chat)) AnswerScope.KNOWLEDGE else AnswerScope.GENERAL,
            params = samplingParams(),
            model = selectModelForChat?.invoke(persona, chatModelId) ?: selectModel?.invoke(persona),
            interactionMode = ChatThreadMetadata.interactionMode(chat),
            needsApproval = ChatThreadMetadata.needsApproval(chat),
            frontmatter = chat.frontmatter,
        )
    }

    /** Legacy one-turn facade; the session controller uses [runPrepared] after queue admission. */
    public fun send(
        chatDocId: DocId,
        text: String,
    ): Flow<Segment> = execute({ admit(chatDocId, text) }, {}, {}, persist = true)

    /** Runs one already committed USER. Collection is owned by the session, never a composable. */
    public fun runPrepared(
        turn: PreparedChatTurn,
        onContext: (TurnPromptContext) -> Unit,
        onDone: (StopReason) -> Unit,
    ): Flow<Segment> = execute({ turn }, onContext, onDone, persist = false)

    /**
     * Memory-only temporary/incognito chat execution (skein-4v3c).
     *
     * Never writes documents, messages, drafts, citations, or follow-up state to
     * [vaultRepository]. Shares the single engine gate, optional read-only
     * Knowledge retrieval, exact prompt budgeting, streaming, and citation
     * parsing.
     */
    public fun runEphemeral(
        priorHistory: List<Message>,
        text: String,
        spaceId: PersonaId?,
        answerScope: AnswerScope,
        modelId: ModelId? = null,
        systemInstructionOverride: String? = null,
        temperatureOverride: Float? = null,
        maxTokensOverride: Int? = null,
        ownerId: String? = null,
        onActivity: (List<TurnActivityStep>) -> Unit = {},
        onCitations: (Map<Int, Retrieved>) -> Unit = {},
        onDone: (StopReason) -> Unit = {},
    ): Flow<Segment> =
        channelFlow {
            if (!turnGate.tryLock()) throw InferenceException.Busy()
            preparationCancelled = false
            activeEphemeralOwnerId = ownerId ?: "ephemeral"
            try {
                val persona =
                    if (spaceId == null) {
                        personaProvider()
                    } else {
                        requireNotNull(
                            personaById?.invoke(spaceId) ?: personaProvider()?.takeIf { it.id == spaceId },
                        ) { "The selected Space is unavailable" }
                    }
                val promptPersona =
                    effectivePersona(persona, ChatInteractionMode.CHAT, answerScope, systemInstructionOverride)
                val selection =
                    selectModelForChat?.invoke(persona, modelId) ?: selectModel?.invoke(persona)
                when {
                    selection != null -> selection.prepare()
                    prepareModel != null -> prepareModel.invoke(persona)
                    else -> warmUp()
                }
                if (preparationCancelled) throw CancellationException("ephemeral prompt preparation cancelled")
                val activitySteps = mutableListOf<TurnActivityStep>()
                val retrievalStart = System.nanoTime()
                val retrieved =
                    if (answerScope == AnswerScope.KNOWLEDGE) {
                        retrievalService.retrieveContext(text, RETRIEVAL_K, persona?.id)
                    } else {
                        emptyList()
                    }
                if (answerScope == AnswerScope.KNOWLEDGE) {
                    val retrievalMs = (System.nanoTime() - retrievalStart) / 1_000_000L
                    val uniqueDocs = retrieved.map { it.docTitle }.distinct()
                    activitySteps +=
                        TurnActivityStep(
                            label = "Searched Knowledge",
                            detail =
                                if (retrieved.isEmpty()) {
                                    "no matching notes"
                                } else {
                                    val docsWord = if (uniqueDocs.size == 1) "note" else "notes"
                                    val passWord = if (retrieved.size == 1) "passage" else "passages"
                                    "${uniqueDocs.size} $docsWord · ${retrieved.size} $passWord"
                                },
                            durationMs = retrievalMs,
                            succeeded = retrieved.isNotEmpty(),
                            sources = uniqueDocs,
                        )
                }
                currentCoroutineContext().ensureActive()
                if (preparationCancelled) throw CancellationException("ephemeral prompt preparation cancelled")
                val baseParams = samplingParams()
                val params =
                    baseParams.copy(
                        temperature = temperatureOverride ?: baseParams.temperature,
                        maxTokens = maxTokensOverride ?: baseParams.maxTokens,
                    )
                val budget = budgetFor(params.maxTokens, AnswerPolicy.systemPrompt(promptPersona, answerScope))
                val assembled =
                    if (measurePrompt != null) {
                        ExactPromptAssembler(promptAssembler) { prompt, sampling ->
                            if (preparationCancelled) {
                                throw CancellationException(
                                    "ephemeral prompt preparation cancelled",
                                )
                            }
                            measurePrompt.invoke(prompt, sampling).also {
                                if (preparationCancelled) {
                                    throw CancellationException("ephemeral prompt preparation cancelled")
                                }
                            }
                        }.assemble(
                            promptPersona,
                            priorHistory,
                            retrieved,
                            text,
                            budget,
                            countTokens,
                            answerScope,
                            params,
                        )
                    } else {
                        promptAssembler.assemble(
                            promptPersona,
                            priorHistory,
                            retrieved,
                            text,
                            budget,
                            countTokens,
                            answerScope,
                        )
                    }
                if (preparationCancelled) throw CancellationException("ephemeral prompt preparation cancelled")
                onActivity(activitySteps.toList())
                onCitations(assembled.citations)
                val noEvidence =
                    answerScope == AnswerScope.KNOWLEDGE &&
                        !retrievalService.acceptsEvidence(text, assembled.citations.values.toList())
                if (noEvidence) {
                    send(Segment.Text(NO_KNOWLEDGE_EVIDENCE))
                    onDone(StopReason.EOS)
                    return@channelFlow
                }
                val parser = CitationParser(assembled.citations)
                val pending = mutableListOf<Segment>()
                val pendingLock = Mutex()
                var doneReason: StopReason? = null

                suspend fun drainPending() {
                    val batch =
                        pendingLock.withLock {
                            if (pending.isEmpty()) return@withLock null
                            pending.toList().also { pending.clear() }
                        } ?: return
                    val buf = StringBuilder()
                    for (segment in batch) {
                        when (segment) {
                            is Segment.Text -> buf.append(segment.text)
                            is Segment.Citation -> {
                                if (buf.isNotEmpty()) {
                                    send(Segment.Text(buf.toString()))
                                    buf.setLength(0)
                                }
                                send(segment)
                            }
                        }
                    }
                    if (buf.isNotEmpty()) send(Segment.Text(buf.toString()))
                }
                val ticker =
                    launch {
                        while (isActive) {
                            delay(coalesceInterval)
                            drainPending()
                        }
                    }
                try {
                    engine.stream(assembled.prompt, params).collect { token ->
                        when (token) {
                            is Token.Text -> {
                                val segments = parser.push(token.text) + parser.drainReadyText()
                                if (segments.isNotEmpty()) pendingLock.withLock { pending += segments }
                            }
                            is Token.Done -> doneReason = token.reason
                        }
                    }
                } finally {
                    ticker.cancel()
                }
                val trailing = parser.flush()
                if (trailing.isNotEmpty()) pendingLock.withLock { pending += trailing }
                drainPending()
                onDone(doneReason ?: StopReason.EOS)
            } finally {
                activeEphemeralOwnerId = null
                turnGate.unlock()
            }
        }.buffer(Channel.UNLIMITED)

    internal fun finalizer(): TurnFinalizer = TurnFinalizer(vaultRepository)

    internal fun publishOutcome(
        snapshot: TurnAnswerSnapshot,
        message: Message?,
    ) {
        synchronized(outcomeMonitor) {
            val outcome = retainedOutcome(snapshot.outcome(message))
            _lastOutcome.value = outcome
            if (outcome != null) followUpContext.committed(snapshot, message)
        }
    }

    public fun clearSessionState() {
        synchronized(outcomeMonitor) {
            _lastOutcome.value = null
            preparationCancelled = true
            followUpContext.close()
            deletedDocuments.clear()
        }
    }

    /** Postcommit only. Late publication cannot restore deleted source offers or this chat's outcome. */
    public fun invalidateCommittedDocument(documentId: DocId) {
        synchronized(outcomeMonitor) {
            deletedDocuments += documentId
            followUpContext.invalidate(documentId)
            _lastOutcome.value = _lastOutcome.value?.let(::retainedOutcome)
        }
    }

    internal fun retainedOutcome(outcome: TurnOutcome): TurnOutcome? =
        synchronized(outcomeMonitor) {
            if (outcome.chatDocId in deletedDocuments) return@synchronized null
            if (outcome.retrieved.none { it.docId in deletedDocuments } &&
                outcome.assembled.citations.values
                    .none { it.docId in deletedDocuments }
            ) {
                return@synchronized outcome
            }
            outcome.copy(
                retrieved = outcome.retrieved.filterNot { it.docId in deletedDocuments },
                assembled =
                    outcome.assembled.copy(
                        // Prompt text contains verbatim evidence; do not try to redact by substring.
                        // The inspector only needs the surviving indexed offers and budget metadata.
                        prompt = Prompt(emptyList()),
                        citations = outcome.assembled.citations.filterValues { it.docId !in deletedDocuments },
                    ),
            )
        }

    private fun execute(
        admission: suspend () -> PreparedChatTurn,
        onContext: (TurnPromptContext) -> Unit,
        onDone: (StopReason) -> Unit,
        persist: Boolean,
    ): Flow<Segment> =
        channelFlow {
            if (!turnGate.tryLock()) throw InferenceException.Busy()
            preparationCancelled = false
            try {
                val turn = admission()
                activeChatId = turn.chatId
                val chatDocId = turn.chatId
                val text = turn.user.contentMd
                val persona = turn.persona
                val answerScope = turn.answerScope
                // Later queued messages must never enter this turn's history.
                val transcript = vaultRepository.listMessages(chatDocId)
                val userIndex = transcript.indexOfFirst { it.id == turn.user.id }
                check(userIndex >= 0) { "The unanswered message is unavailable" }
                val priorHistory = transcript.take(userIndex)
                val modelId =
                    when {
                        turn.selectedModel != null -> {
                            turn.selectedModel.prepare()
                            turn.selectedModel.modelId
                        }
                        prepareModel != null -> prepareModel.invoke(persona)
                        else -> {
                            warmUp()
                            null
                        }
                    }
                if (preparationCancelled) throw CancellationException("prompt preparation cancelled")
                val contextualService = retrievalService as? ContextualRetrievalService
                val contextRequest =
                    if (answerScope == AnswerScope.KNOWLEDGE && contextualService != null) {
                        followUpContext.request(turn, priorHistory, RETRIEVAL_K)
                    } else {
                        null
                    }
                val activitySteps = mutableListOf<TurnActivityStep>()
                val threadRefStart = System.nanoTime()
                val threadRefPassages =
                    try {
                        resolveThreadReferencePassages(
                            vaultRepository,
                            chatDocId,
                            persona?.id,
                            text,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        emptyList()
                    }
                if (threadRefPassages.isNotEmpty()) {
                    val threadRefMs = (System.nanoTime() - threadRefStart) / 1_000_000L
                    activitySteps +=
                        TurnActivityStep(
                            label = "Referenced threads",
                            detail =
                                if (threadRefPassages.size == 1) {
                                    "1 thread"
                                } else {
                                    "${threadRefPassages.size} threads"
                                },
                            durationMs = threadRefMs,
                            succeeded = true,
                            sources = threadRefPassages.map { it.docTitle }.distinct(),
                        )
                }
                val retrievalStart = System.nanoTime()
                val knowledgeRetrieved =
                    if (contextRequest != null) {
                        checkNotNull(contextualService).retrieveContext(contextRequest).evidence
                    } else if (answerScope == AnswerScope.KNOWLEDGE) {
                        retrievalService.retrieveContext(text, RETRIEVAL_K, persona?.id)
                    } else {
                        emptyList()
                    }
                val retrieved = threadRefPassages + knowledgeRetrieved
                if (answerScope == AnswerScope.KNOWLEDGE) {
                    val retrievalMs = (System.nanoTime() - retrievalStart) / 1_000_000L
                    val uniqueDocs = knowledgeRetrieved.map { it.docTitle }.distinct()
                    activitySteps +=
                        TurnActivityStep(
                            label = "Searched Knowledge",
                            detail =
                                if (knowledgeRetrieved.isEmpty()) {
                                    "no matching notes"
                                } else {
                                    val docsWord = if (uniqueDocs.size == 1) "note" else "notes"
                                    val passWord = if (knowledgeRetrieved.size == 1) "passage" else "passages"
                                    "${uniqueDocs.size} $docsWord · ${knowledgeRetrieved.size} $passWord"
                                },
                            durationMs = retrievalMs,
                            succeeded = knowledgeRetrieved.isNotEmpty(),
                            sources = uniqueDocs,
                        )
                }
                currentCoroutineContext().ensureActive()
                if (preparationCancelled) throw CancellationException("prompt preparation cancelled")
                val params = turn.params
                val mode = turn.interactionMode
                val agentToolsEnabled = mode == ChatInteractionMode.AGENT && answerScope == AnswerScope.KNOWLEDGE
                val promptPersona = effectivePersona(persona, mode, answerScope)
                val budget = budgetFor(params.maxTokens, AnswerPolicy.systemPrompt(promptPersona, answerScope))

                suspend fun assemblePrompt(
                    history: List<Message>,
                    ev: List<Retrieved>,
                    queryText: String,
                ): AssembledPrompt =
                    if (measurePrompt != null) {
                        ExactPromptAssembler(promptAssembler) { prompt, sampling ->
                            if (preparationCancelled) throw CancellationException("prompt preparation cancelled")
                            measurePrompt.invoke(prompt, sampling).also {
                                if (preparationCancelled) throw CancellationException("prompt preparation cancelled")
                            }
                        }.assemble(promptPersona, history, ev, queryText, budget, countTokens, answerScope, params)
                    } else {
                        promptAssembler.assemble(
                            promptPersona,
                            history,
                            ev,
                            queryText,
                            budget,
                            countTokens,
                            answerScope,
                        )
                    }

                var finalPromptHistory = priorHistory
                var finalRetrieved = retrieved
                var agentGatheredEvidence = false
                if (agentToolsEnabled) {
                    val defaultSpaceId = runCatching { personaProvider()?.id }.getOrNull()
                    val tools =
                        VaultToolsRuntime(
                            repository = vaultRepository,
                            retrievalService = retrievalService,
                            allowedSpaceId = persona?.id,
                            indexStore = indexStore,
                            defaultSpaceId = defaultSpaceId,
                        )
                    val agentHistory = priorHistory.toMutableList()
                    val agentRetrieved = retrieved.toMutableList()
                    val seenEvidenceKeys =
                        retrieved.mapTo(mutableSetOf()) { it.docId to it.text }
                    var syntheticChunkId = -1L
                    var lastToolCall: VaultAgentToolCall? = null

                    for (step in 0 until VaultAgentLoop.MAX_STEPS) {
                        currentCoroutineContext().ensureActive()
                        if (preparationCancelled) throw CancellationException("prompt preparation cancelled")
                        val stepAssembled = assemblePrompt(agentHistory, agentRetrieved, text)

                        // Peek leading tokens ONLY while they could still be a ` ```vault-tool ` block.
                        // As soon as output diverges into normal prose, switch immediately to live
                        // streaming with `onContext` so Stop/Vault Lock preserves partial answers (PP-64).
                        val prefixBuf = StringBuilder()
                        var liveStreaming = false
                        var liveContext: TurnPromptContext? = null
                        var liveParser: CitationParser? = null
                        val liveRawText = StringBuilder()
                        val liveAllSegments = mutableListOf<Segment>()
                        val livePending = mutableListOf<Segment>()
                        val livePendingLock = Mutex()
                        var liveTicker: kotlinx.coroutines.Job? = null
                        var stepReason: StopReason? = null
                        var abortedNoEvidence = false

                        suspend fun drainLive() {
                            val batch =
                                livePendingLock.withLock {
                                    if (livePending.isEmpty()) return@withLock null
                                    livePending.toList().also { livePending.clear() }
                                } ?: return
                            val buf = StringBuilder()
                            for (segment in batch) {
                                when (segment) {
                                    is Segment.Text -> buf.append(segment.text)
                                    is Segment.Citation -> {
                                        if (buf.isNotEmpty()) {
                                            send(Segment.Text(buf.toString()))
                                            buf.setLength(0)
                                        }
                                        send(segment)
                                    }
                                }
                            }
                            if (buf.isNotEmpty()) send(Segment.Text(buf.toString()))
                        }

                        suspend fun startLiveStream(initialChunk: String) {
                            val stepContextCurrent =
                                contextRequest == null ||
                                    checkNotNull(contextualService).isContextCurrent(
                                        contextRequest,
                                        stepAssembled.citations.values.toList(),
                                    )
                            val hasThreadRef =
                                stepAssembled.citations.values.any { it.sourceKind == DocumentKind.CHAT }
                            val hasEvidence =
                                stepContextCurrent &&
                                    (
                                        agentGatheredEvidence ||
                                            hasThreadRef ||
                                            retrievalService.acceptsEvidence(
                                                text,
                                                stepAssembled.citations.values.toList(),
                                            )
                                    )
                            if (!hasEvidence) {
                                abortedNoEvidence = true
                                engine.cancel()
                                return
                            }
                            liveStreaming = true
                            val ctx =
                                TurnPromptContext(
                                    turn,
                                    agentRetrieved.toList(),
                                    stepAssembled,
                                    modelId,
                                    false,
                                    activitySteps.toList(),
                                )
                            liveContext = ctx
                            onContext(ctx)
                            val parser = CitationParser(stepAssembled.citations)
                            liveParser = parser
                            liveTicker =
                                launch {
                                    while (isActive) {
                                        delay(coalesceInterval)
                                        drainLive()
                                    }
                                }
                            liveRawText.append(initialChunk)
                            val segs = parser.push(initialChunk) + parser.drainReadyText()
                            if (segs.isNotEmpty()) {
                                liveAllSegments += segs
                                livePendingLock.withLock { livePending += segs }
                            }
                        }

                        try {
                            engine.stream(stepAssembled.prompt, params).collect { token ->
                                when (token) {
                                    is Token.Text -> {
                                        if (abortedNoEvidence) return@collect
                                        if (liveStreaming) {
                                            liveRawText.append(token.text)
                                            val parser = checkNotNull(liveParser)
                                            val segs = parser.push(token.text) + parser.drainReadyText()
                                            if (segs.isNotEmpty()) {
                                                liveAllSegments += segs
                                                livePendingLock.withLock { livePending += segs }
                                            }
                                        } else {
                                            prefixBuf.append(token.text)
                                            if (!VaultAgentLoop.couldBeToolFencePrefix(prefixBuf.toString())) {
                                                startLiveStream(prefixBuf.toString())
                                            }
                                        }
                                    }
                                    is Token.Done -> stepReason = token.reason
                                }
                            }
                        } finally {
                            liveTicker?.cancel()
                        }

                        if (abortedNoEvidence) {
                            val abstainedAssembly =
                                promptAssembler
                                    .assemble(
                                        promptPersona,
                                        priorHistory,
                                        emptyList(),
                                        text,
                                        budget,
                                        countTokens,
                                        answerScope,
                                    ).copy(
                                        droppedRetrievedItems = agentRetrieved.size,
                                        formattedTokens = null,
                                    )
                            val ctx =
                                TurnPromptContext(
                                    turn,
                                    agentRetrieved.toList(),
                                    abstainedAssembly,
                                    modelId,
                                    true,
                                    activitySteps.toList(),
                                )
                            onContext(ctx)
                            val segs = listOf(Segment.Text(NO_KNOWLEDGE_EVIDENCE))
                            send(segs.single())
                            val snapshot = TurnAnswerSnapshot(ctx, NO_KNOWLEDGE_EVIDENCE, segs, StopReason.EOS)
                            if (persist) {
                                publishOutcome(
                                    snapshot,
                                    (finalizer().persist(snapshot) { true } as TurnPersistResult.Committed).message,
                                )
                            }
                            onDone(StopReason.EOS)
                            return@channelFlow
                        }

                        val resolvedReason = stepReason ?: StopReason.EOS
                        if (liveStreaming) {
                            val trailing = checkNotNull(liveParser).flush()
                            if (trailing.isNotEmpty()) {
                                liveAllSegments += trailing
                                livePendingLock.withLock { livePending += trailing }
                            }
                            drainLive()
                            if (persist) {
                                val snapshot =
                                    TurnAnswerSnapshot(
                                        checkNotNull(liveContext),
                                        liveRawText.toString(),
                                        liveAllSegments.toList(),
                                        resolvedReason,
                                    )
                                publishOutcome(
                                    snapshot,
                                    (finalizer().persist(snapshot) { true } as TurnPersistResult.Committed).message,
                                )
                            }
                            onDone(resolvedReason)
                            return@channelFlow
                        }

                        // Still inside tool-fence buffer when stream ended.
                        val stepText = prefixBuf.toString()
                        if (resolvedReason == StopReason.CANCELLED || preparationCancelled) {
                            // Never persist partial raw tool JSON when stopped mid-tool-call.
                            val ctx =
                                TurnPromptContext(
                                    turn,
                                    agentRetrieved.toList(),
                                    stepAssembled,
                                    modelId,
                                    false,
                                    activitySteps.toList(),
                                )
                            onContext(ctx)
                            if (persist) {
                                val snapshot = TurnAnswerSnapshot(ctx, "", emptyList(), StopReason.CANCELLED)
                                publishOutcome(
                                    snapshot,
                                    (finalizer().persist(snapshot) { true } as TurnPersistResult.Committed).message,
                                )
                            }
                            onDone(StopReason.CANCELLED)
                            return@channelFlow
                        }

                        val toolCall = VaultAgentLoop.parseToolCall(stepText)
                        if (toolCall == null || toolCall == lastToolCall) {
                            // Not a valid new tool call — fall through to the final streaming answer.
                            break
                        }
                        lastToolCall = toolCall
                        val execution =
                            VaultAgentLoop.execute(tools, toolCall) { syntheticChunkId-- }
                        activitySteps += execution.activityStep
                        for (item in execution.retrievedItems) {
                            if (seenEvidenceKeys.add(item.docId to item.text)) {
                                agentRetrieved += item
                                agentGatheredEvidence = true
                            }
                        }
                        // Only fixed non-content status enters synthetic turn history; all untrusted
                        // vault text stays inside PromptGuard-wrapped <<<DATA N>>> blocks in `agentRetrieved`.
                        agentHistory +=
                            Message(
                                id = "agent-call-$step",
                                chatDocId = chatDocId,
                                role = Role.ASSISTANT,
                                contentMd = "Checked vault via ${toolCall.name}.",
                                modelId = modelId,
                                retrievedChunks = emptyList(),
                                createdAt = 0L,
                            )
                        agentHistory +=
                            Message(
                                id = "agent-obs-$step",
                                chatDocId = chatDocId,
                                role = Role.USER,
                                contentMd = execution.statusSummary,
                                modelId = null,
                                retrievedChunks = emptyList(),
                                createdAt = 0L,
                            )
                    }
                    finalPromptHistory = agentHistory
                    finalRetrieved = agentRetrieved.toList()
                }

                val assembled = assemblePrompt(finalPromptHistory, finalRetrieved, text)
                if (preparationCancelled) throw CancellationException("prompt preparation cancelled")
                val contextCurrent =
                    contextRequest == null ||
                        checkNotNull(
                            contextualService,
                        ).isContextCurrent(contextRequest, assembled.citations.values.toList())
                currentCoroutineContext().ensureActive()
                if (preparationCancelled) throw CancellationException("prompt preparation cancelled")
                val hasSurvivingThreadRef =
                    assembled.citations.values.any { it.sourceKind == DocumentKind.CHAT }
                val noEvidence =
                    !contextCurrent ||
                        (
                            answerScope == AnswerScope.KNOWLEDGE &&
                                !agentGatheredEvidence &&
                                !hasSurvivingThreadRef &&
                                !retrievalService.acceptsEvidence(text, assembled.citations.values.toList())
                        )
                // A supporting tail chunk can be removed by either budget pass.
                // An application-owned abstention uses no sources or model prompt.
                val finalAssembly =
                    if (noEvidence) {
                        promptAssembler
                            .assemble(
                                promptPersona,
                                priorHistory,
                                emptyList(),
                                text,
                                budget,
                                countTokens,
                                answerScope,
                            ).copy(
                                droppedRetrievedItems = finalRetrieved.size,
                                formattedTokens = null,
                            )
                    } else {
                        assembled
                    }
                if (preparationCancelled) throw CancellationException("prompt preparation cancelled")
                val context =
                    TurnPromptContext(
                        turn,
                        finalRetrieved,
                        finalAssembly,
                        modelId,
                        noEvidence,
                        activitySteps.toList(),
                    )
                onContext(context)
                if (noEvidence) {
                    val segments = listOf(Segment.Text(NO_KNOWLEDGE_EVIDENCE))
                    send(segments.single())
                    val snapshot = TurnAnswerSnapshot(context, NO_KNOWLEDGE_EVIDENCE, segments, StopReason.EOS)
                    if (persist) {
                        publishOutcome(
                            snapshot,
                            (finalizer().persist(snapshot) { true } as TurnPersistResult.Committed).message,
                        )
                    }
                    onDone(StopReason.EOS)
                    return@channelFlow
                }
                val parser = CitationParser(assembled.citations)
                val rawText = StringBuilder()
                val allSegments = mutableListOf<Segment>()
                val pending = mutableListOf<Segment>()
                val pendingLock = Mutex()
                var doneReason: StopReason? = null

                suspend fun drainPending() {
                    val batch =
                        pendingLock.withLock {
                            if (pending.isEmpty()) return@withLock null
                            pending.toList().also { pending.clear() }
                        } ?: return
                    val text = StringBuilder()
                    for (segment in batch) {
                        when (segment) {
                            is Segment.Text -> text.append(segment.text)
                            is Segment.Citation -> {
                                if (text.isNotEmpty()) {
                                    send(Segment.Text(text.toString()))
                                    text.setLength(0)
                                }
                                send(segment)
                            }
                        }
                    }
                    if (text.isNotEmpty()) send(Segment.Text(text.toString()))
                }
                val ticker =
                    launch {
                        while (isActive) {
                            delay(coalesceInterval)
                            drainPending()
                        }
                    }
                try {
                    engine.stream(assembled.prompt, params).collect { token ->
                        when (token) {
                            is Token.Text -> {
                                rawText.append(token.text)
                                val segments = parser.push(token.text) + parser.drainReadyText()
                                if (segments.isNotEmpty()) {
                                    allSegments += segments
                                    pendingLock.withLock { pending += segments }
                                }
                            }
                            is Token.Done -> doneReason = token.reason
                        }
                    }
                } finally {
                    ticker.cancel()
                }
                val trailing = parser.flush()
                if (trailing.isNotEmpty()) {
                    allSegments += trailing
                    pendingLock.withLock { pending += trailing }
                }
                drainPending()
                val reason = doneReason ?: StopReason.EOS
                if (persist) {
                    val snapshot = TurnAnswerSnapshot(context, rawText.toString(), allSegments.toList(), reason)
                    publishOutcome(
                        snapshot,
                        (finalizer().persist(snapshot) { true } as TurnPersistResult.Committed).message,
                    )
                }
                onDone(reason)
            } finally {
                activeChatId = null
                turnGate.unlock()
            }
        }.buffer(Channel.UNLIMITED)

    private fun effectivePersona(
        base: Persona?,
        mode: ChatInteractionMode,
        answerScope: AnswerScope,
        systemInstructionOverride: String? = null,
    ): Persona? {
        val addition =
            when {
                !systemInstructionOverride.isNullOrBlank() -> systemInstructionOverride.trim()
                mode == ChatInteractionMode.PLAN -> VaultAgentLoop.PLAN_SYSTEM_INSTRUCTIONS
                mode == ChatInteractionMode.AGENT && answerScope == AnswerScope.KNOWLEDGE ->
                    VaultAgentLoop.AGENT_SYSTEM_INSTRUCTIONS
                else -> null
            } ?: return base
        val combined =
            listOfNotNull(base?.systemPrompt?.trim()?.takeIf { it.isNotEmpty() }, addition)
                .joinToString("\n\n")
        return base?.copy(systemPrompt = combined)
            ?: Persona(
                id = "mode-overlay",
                name = "Skein",
                systemPrompt = combined,
                defaultModel = null,
                createdAt = 0L,
            )
    }

    private companion object {
        val COALESCE_INTERVAL_DEFAULT: Duration = 30.milliseconds
    }
}
