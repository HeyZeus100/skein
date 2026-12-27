// skein-nxk (E4.I3): `onTokens` batching and backpressure,
// POST_REVIEW_RESOLUTIONS.md §3.2 rule 4 and `IInferenceCallback`'s KDoc.
//
// Batching, because a Binder transaction per token at 40 tok/s is 40
// transactions a second against a buffer shared with every other IPC in the
// process. Backpressure, because a client that stops draining must cost the
// service BOUNDED memory: the queue holds at most
// `TransportRules.MAX_INFLIGHT_TOKEN_BATCHES` batches and the oldest is shed
// first, with the count surfaced as `onTokens(…, dropped)` so the client can
// show "output truncated for speed" rather than silently rendering a gap.
//
// The clock and the in-flight count are injected so the whole policy is
// JVM-testable without a Binder.

package app.skein.inference.service

import app.skein.ipc.TransportRules

/** One `onTokens` payload. */
data class TokenBatch(
    val pieces: Array<String>,
    val ids: IntArray,
    /** Pieces shed under backpressure since the last delivered batch. */
    val dropped: Int,
) {
    // Array fields: data-class equals would compare identity. Only the tests
    // compare batches, and they compare the fields, but an incorrect equals on
    // a public type is a trap for the next caller.
    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is TokenBatch &&
                    pieces.contentEquals(other.pieces) &&
                    ids.contentEquals(other.ids) &&
                    dropped == other.dropped
            )

    override fun hashCode(): Int = (pieces.contentHashCode() * 31 + ids.contentHashCode()) * 31 + dropped
}

/**
 * Batches generated tokens into `onTokens` payloads bounded by count, time,
 * byte size, and in-flight backpressure.
 */
class TokenBatcher private constructor(
    private val nowNanos: () -> Long,
    private val tryDeliver: (TokenBatch) -> Boolean,
) {
    /**
     * @param nowNanos monotonic clock; production passes `System::nanoTime`.
     * @param inFlightBatches how many batches the transport believes are still
     *   outstanding toward the client.
     * @param emit delivers a batch when under [TransportRules.MAX_INFLIGHT_TOKEN_BATCHES].
     */
    constructor(
        nowNanos: () -> Long,
        inFlightBatches: () -> Int,
        emit: (TokenBatch) -> Unit,
    ) : this(
        nowNanos = nowNanos,
        tryDeliver = { batch ->
            if (TransportRules.shouldDropOldestBatch(inFlightBatches())) {
                false
            } else {
                emit(batch)
                true
            }
        },
    )

    private val pieces = mutableListOf<String>()
    private val ids = mutableListOf<Int>()
    private var bytes: Long = 0L
    private var windowStartNanos: Long? = null

    /** Pieces shed under backpressure and not yet reported to the client. */
    var droppedPieces: Int = 0
        private set

    /**
     * Adds one token's text, flushing buffered pieces first if appending would
     * exceed [TransportRules.TOKEN_BATCH_MAX_BYTES]. A single piece whose own
     * encoded size exceeds [TransportRules.TOKEN_BATCH_MAX_BYTES] is shed
     * (incrementing [droppedPieces]) so no emitted batch ever exceeds 16 KiB.
     */
    fun offer(
        piece: String,
        id: Int,
    ) {
        val pieceBytes = piece.length.toLong() * 2L + ID_BYTES
        if (pieceBytes > TransportRules.TOKEN_BATCH_MAX_BYTES) {
            if (pieces.isNotEmpty()) {
                flush()
            }
            droppedPieces = saturatingAdd(droppedPieces, 1)
            return
        }
        if (pieces.isNotEmpty() && bytes + pieceBytes > TransportRules.TOKEN_BATCH_MAX_BYTES) {
            flush()
        }
        val now = nowNanos()
        if (windowStartNanos == null) windowStartNanos = now
        pieces += piece
        ids += id
        bytes += pieceBytes

        val elapsed = now - (windowStartNanos ?: now)
        val due =
            pieces.size >= TransportRules.TOKEN_BATCH_MAX_TOKENS ||
                bytes >= TransportRules.TOKEN_BATCH_MAX_BYTES ||
                elapsed >= TransportRules.TOKEN_BATCH_INTERVAL_MS * NANOS_PER_MILLI
        if (due) flush()
    }

    /**
     * Delivers whatever is buffered, or sheds it when the client is at the
     * in-flight ceiling and no queued batch can be evicted.
     */
    fun flush() {
        if (pieces.isEmpty()) {
            windowStartNanos = null
            return
        }
        val batch = TokenBatch(pieces.toTypedArray(), ids.toIntArray(), droppedPieces)
        if (tryDeliver(batch)) {
            droppedPieces = 0
        } else {
            droppedPieces = saturatingAdd(droppedPieces, pieces.size)
        }
        reset()
    }

    /**
     * Terminal flush called once before `onDone`. Flushes any buffered pieces
     * under the bounded backpressure policy and, if shed pieces remain
     * unreported afterward, reports them only when delivery stays within
     * [TransportRules.MAX_INFLIGHT_TOKEN_BATCHES].
     *
     * Returns `true` iff all buffered pieces and [droppedPieces] were delivered
     * (`droppedPieces == 0`), or `false` if the transport remained saturated
     * with no eviction path (for example the legacy 3-argument constructor at
     * the 8-batch ceiling, or when bounded delivery itself returns `false`).
     * Callers requiring guaranteed terminal drop delivery under a full queue
     * should construct via [withBoundedDelivery] backed by
     * [CallbackDispatcher.deliverTokens], and drain any remaining unreported
     * count via [drainDroppedPieces] as a terminal fallback when `finish`
     * returns `false`.
     */
    fun finish(): Boolean {
        flush()
        if (droppedPieces > 0) {
            val report = TokenBatch(emptyArray(), IntArray(0), droppedPieces)
            if (tryDeliver(report)) {
                droppedPieces = 0
            }
        }
        return droppedPieces == 0
    }

    /**
     * Returns and clears any remaining unreported [droppedPieces] after a
     * saturated [finish] so a caller handing off terminal drop reporting to a
     * deferred control callback never double-reports drops.
     */
    fun drainDroppedPieces(): Int {
        val unreported = droppedPieces
        droppedPieces = 0
        return unreported
    }

    private fun reset() {
        pieces.clear()
        ids.clear()
        bytes = 0L
        windowStartNanos = null
    }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L

        /** A token id is a 4-byte int; counted so a batch of long pieces flushes on bytes. */
        private const val ID_BYTES = 4

        /**
         * Creates a batcher whose transport enforces the bounded in-flight
         * ceiling atomically (including oldest-first eviction) and returns
         * whether the batch was accepted.
         */
        fun withBoundedDelivery(
            nowNanos: () -> Long,
            tryDeliver: (TokenBatch) -> Boolean,
        ): TokenBatcher = TokenBatcher(nowNanos = nowNanos, tryDeliver = tryDeliver)

        private fun saturatingAdd(
            a: Int,
            b: Int,
        ): Int = (a.toLong() + b.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
