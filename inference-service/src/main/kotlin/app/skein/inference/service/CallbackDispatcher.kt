// skein-nxk (E4.I3): the outbound half of POST_REVIEW_RESOLUTIONS.md §3.2
// rule 4.
//
// `IInferenceCallback` is entirely `oneway`, so the service never blocks on the
// client's Binder thread pool — but `oneway` is not free: transactions queue in
// a per-process buffer, and a client that stops draining turns an unbounded
// producer (the sampler) into unbounded kernel-side memory. Rule 4's answer is
// a bounded queue on OUR side with the OLDEST batch shed first, and the count
// surfaced through `onTokens(…, dropped)`.
//
// Why oldest-first: the newest tokens are the ones the user is waiting to see.
// Dropping the newest to preserve the oldest would make a struggling client
// render a stale prefix and then jump; dropping the oldest makes it render a
// gap and catch up, which is what "output truncated for speed" means.

package app.skein.inference.service

import app.skein.ipc.TransportRules
import java.util.concurrent.atomic.AtomicInteger

/**
 * Delivers callback work on its own thread, tracking how much is outstanding
 * and enforcing the bounded oldest-first `onTokens` queue (rule 4).
 *
 * [inFlight] counts the bounded token-batch backlog (plus any legacy counted
 * [deliver] tasks). Terminal control deliveries (`onDone`, `onError`) use
 * [deliverControl] so they stay strictly FIFO behind queued `onTokens` without
 * pushing [inFlight] past [TransportRules.MAX_INFLIGHT_TOKEN_BATCHES].
 */
class CallbackDispatcher(
    private val worker: TaskRunner = InferenceWorker("skein-inference-cb"),
) {
    private sealed interface Entry {
        class Control(
            val delivery: () -> Unit,
            val countedInFlight: Boolean,
        ) : Entry

        class Tokens(
            val generationId: Long,
            val batch: TokenBatch,
            val deliverBatch: (TokenBatch) -> Unit,
        ) : Entry
    }

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    private val pending = AtomicInteger(0)

    /** Token batches (and counted generic deliveries) accepted and not yet finished. */
    val inFlight: Int get() = pending.get()

    /**
     * Queues a counted [delivery] for the client.
     *
     * Failures are swallowed deliberately: every delivery is a `oneway` Binder
     * call to a process we do not control, and a dead or wedged client must not
     * take the service's worker down with it. Death is observed through
     * `linkToDeath`, which cancels the request — that is the path that reacts,
     * not this one.
     */
    fun deliver(delivery: () -> Unit) {
        synchronized(lock) {
            queue.addLast(Entry.Control(delivery, countedInFlight = true))
            pending.incrementAndGet()
        }
        worker.post { drainNext() }
    }

    /**
     * Queues an uncounted terminal control callback (`onDone` or `onError`) in
     * strict FIFO order behind any previously queued `onTokens` batches without
     * consuming a token-batch slot from [inFlight].
     */
    internal fun deliverControl(delivery: () -> Unit) {
        synchronized(lock) {
            queue.addLast(Entry.Control(delivery, countedInFlight = false))
        }
        worker.post { drainNext() }
    }

    /**
     * Queues an `onTokens` [batch] for [generationId] while strictly respecting
     * [TransportRules.MAX_INFLIGHT_TOKEN_BATCHES].
     *
     * [generationId] MUST be unique per generation (never a caller-reusable
     * numeric `requestId`) so eviction and drop accounting never leak across
     * requests.
     *
     * When [inFlight] is below the ceiling, [batch] takes a new queue slot and
     * schedules one drain task. When [inFlight] is already at or above the
     * ceiling:
     * 1. A drop-only report merges into the newest queued batch of
     *    [generationId], if one exists.
     * 2. Otherwise, if an older generation holds at least two queued batches,
     *    its oldest batch is folded into its next queued batch (preserving 100%
     *    of that generation's drop accounting before its `onDone`) to reclaim a
     *    slot for [generationId] without cross-request leakage.
     * 3. Otherwise, the oldest queued batch of [generationId] itself is evicted
     *    in place, carrying its pieces and prior `dropped` count forward onto
     *    [batch].
     *
     * In all eviction/merge paths, neither [inFlight] nor the scheduled task
     * count on [worker] increases. Returns `false` only if no slot can be
     * acquired or reclaimed within the 8-batch ceiling.
     */
    fun deliverTokens(
        generationId: Long,
        batch: TokenBatch,
        deliverBatch: (TokenBatch) -> Unit,
    ): Boolean {
        if (batch.pieces.isEmpty() && batch.dropped <= 0) return true
        val scheduleDrain: Boolean
        synchronized(lock) {
            if (TransportRules.shouldDropOldestBatch(pending.get())) {
                if (batch.pieces.isEmpty()) {
                    val newestIndex = queue.indexOfLast { it is Entry.Tokens && it.generationId == generationId }
                    if (newestIndex >= 0) {
                        val existing = queue[newestIndex] as Entry.Tokens
                        val merged =
                            TokenBatch(
                                pieces = existing.batch.pieces,
                                ids = existing.batch.ids,
                                dropped = saturatingAdd(existing.batch.dropped, batch.dropped),
                            )
                        queue[newestIndex] = Entry.Tokens(generationId, merged, existing.deliverBatch)
                        return true
                    }
                }
                val otherPair = findEvictableOtherGenerationPair(excludeGenerationId = generationId)
                if (otherPair != null) {
                    val (firstIdx, secondIdx) = otherPair
                    val evicted = queue[firstIdx] as Entry.Tokens
                    val successor = queue[secondIdx] as Entry.Tokens
                    val foldedDropped =
                        saturatingAdd(
                            saturatingAdd(evicted.batch.pieces.size, evicted.batch.dropped),
                            successor.batch.dropped,
                        )
                    val updatedSuccessor =
                        TokenBatch(
                            pieces = successor.batch.pieces,
                            ids = successor.batch.ids,
                            dropped = foldedDropped,
                        )
                    queue[secondIdx] = Entry.Tokens(successor.generationId, updatedSuccessor, successor.deliverBatch)
                    queue.removeAt(firstIdx)
                    queue.addLast(Entry.Tokens(generationId, batch, deliverBatch))
                    return true
                }
                if (batch.pieces.isEmpty()) return false
                val oldestIndex = queue.indexOfFirst { it is Entry.Tokens && it.generationId == generationId }
                if (oldestIndex < 0) return false
                val evicted = queue.removeAt(oldestIndex) as Entry.Tokens
                val carriedDropped =
                    saturatingAdd(
                        saturatingAdd(evicted.batch.pieces.size, evicted.batch.dropped),
                        batch.dropped,
                    )
                val replacement =
                    TokenBatch(
                        pieces = batch.pieces,
                        ids = batch.ids,
                        dropped = carriedDropped,
                    )
                queue.addLast(Entry.Tokens(generationId, replacement, deliverBatch))
                scheduleDrain = false
            } else {
                queue.addLast(Entry.Tokens(generationId, batch, deliverBatch))
                pending.incrementAndGet()
                scheduleDrain = true
            }
        }
        if (scheduleDrain) {
            worker.post { drainNext() }
        }
        return true
    }

    /**
     * Finds the oldest queued generation other than [excludeGenerationId] that
     * has at least two queued [Entry.Tokens] entries, returning their indices
     * `(oldestIdx, nextIdx)` so the oldest can be folded into the next without
     * losing drop accounting for that generation.
     */
    private fun findEvictableOtherGenerationPair(excludeGenerationId: Long): Pair<Int, Int>? {
        val firstByGen = HashMap<Long, Int>()
        for (i in queue.indices) {
            val entry = queue[i] as? Entry.Tokens ?: continue
            if (entry.generationId == excludeGenerationId) continue
            val first = firstByGen[entry.generationId]
            if (first != null) {
                return first to i
            }
            firstByGen[entry.generationId] = i
        }
        return null
    }

    private fun drainNext() {
        val entry =
            synchronized(lock) {
                if (queue.isEmpty()) return
                queue.removeFirst()
            }
        try {
            when (entry) {
                is Entry.Control -> entry.delivery()
                is Entry.Tokens -> entry.deliverBatch(entry.batch)
            }
        } catch (e: android.os.RemoteException) {
            // The client went away mid-stream. linkToDeath handles it.
            @Suppress("UNUSED_EXPRESSION")
            e
        } finally {
            val decrementsInFlight =
                when (entry) {
                    is Entry.Tokens -> true
                    is Entry.Control -> entry.countedInFlight
                }
            if (decrementsInFlight) {
                pending.decrementAndGet()
            }
        }
    }

    fun shutdown() = worker.shutdown()

    private companion object {
        fun saturatingAdd(
            a: Int,
            b: Int,
        ): Int = (a.toLong() + b.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
