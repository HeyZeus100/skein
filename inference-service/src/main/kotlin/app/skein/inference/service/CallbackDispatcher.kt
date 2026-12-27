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
 * [inFlight] is the number of callbacks accepted (queued or currently
 * executing) and not yet finished, i.e. the exact backlog rule 4 bounds.
 */
class CallbackDispatcher(
    private val worker: TaskRunner = InferenceWorker("skein-inference-cb"),
) {
    private sealed interface Entry {
        class Control(
            val delivery: () -> Unit,
        ) : Entry

        class Tokens(
            val requestId: Int,
            val batch: TokenBatch,
            val deliverBatch: (TokenBatch) -> Unit,
        ) : Entry
    }

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    private val pending = AtomicInteger(0)

    /** Callbacks accepted (queued or currently executing) and not yet finished. */
    val inFlight: Int get() = pending.get()

    /**
     * Queues a non-token control [delivery] (such as `onDone` or `onError`)
     * for the client.
     *
     * Failures are swallowed deliberately: every delivery is a `oneway` Binder
     * call to a process we do not control, and a dead or wedged client must not
     * take the service's worker down with it. Death is observed through
     * `linkToDeath`, which cancels the request — that is the path that reacts,
     * not this one.
     */
    fun deliver(delivery: () -> Unit) {
        synchronized(lock) {
            queue.addLast(Entry.Control(delivery))
            pending.incrementAndGet()
        }
        worker.post { drainNext() }
    }

    /**
     * Queues an `onTokens` [batch] for [requestId] while strictly respecting
     * [TransportRules.MAX_INFLIGHT_TOKEN_BATCHES].
     *
     * When [inFlight] is below the ceiling, [batch] takes a new queue slot and
     * schedules one drain task. When [inFlight] is already at or above the
     * ceiling, the oldest queued token batch for [requestId] is evicted in
     * place — carrying both its pieces and its prior `dropped` count forward
     * onto the newer batch without exceeding the 8-batch ceiling or posting
     * extra tasks to [worker].
     *
     * Returns `false` if the queue is at or above the ceiling and no queued
     * token batch for [requestId] exists to evict.
     */
    fun deliverTokens(
        requestId: Int,
        batch: TokenBatch,
        deliverBatch: (TokenBatch) -> Unit,
    ): Boolean {
        if (batch.pieces.isEmpty() && batch.dropped <= 0) return true
        val scheduleDrain: Boolean
        synchronized(lock) {
            if (TransportRules.shouldDropOldestBatch(pending.get())) {
                if (batch.pieces.isEmpty()) {
                    val newestIndex = queue.indexOfLast { it is Entry.Tokens && it.requestId == requestId }
                    if (newestIndex < 0) return false
                    val existing = queue[newestIndex] as Entry.Tokens
                    val merged =
                        TokenBatch(
                            pieces = existing.batch.pieces,
                            ids = existing.batch.ids,
                            dropped = saturatingAdd(existing.batch.dropped, batch.dropped),
                        )
                    queue[newestIndex] = Entry.Tokens(requestId, merged, existing.deliverBatch)
                    return true
                }
                val oldestIndex = queue.indexOfFirst { it is Entry.Tokens && it.requestId == requestId }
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
                queue.addLast(Entry.Tokens(requestId, replacement, deliverBatch))
                scheduleDrain = false
            } else {
                queue.addLast(Entry.Tokens(requestId, batch, deliverBatch))
                pending.incrementAndGet()
                scheduleDrain = true
            }
        }
        if (scheduleDrain) {
            worker.post { drainNext() }
        }
        return true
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
            pending.decrementAndGet()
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
