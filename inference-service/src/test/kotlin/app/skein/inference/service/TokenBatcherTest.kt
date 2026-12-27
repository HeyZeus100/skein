// skein-nxk (E4.I3) step 1: `TokenBatcher`.
//
// Two jobs, both from POST_REVIEW_RESOLUTIONS.md §3.2:
//
//   * batching — `onTokens` fires at most every `TOKEN_BATCH_INTERVAL_MS` or
//     every `TOKEN_BATCH_MAX_TOKENS`, whichever comes first, so a 40 tok/s
//     stream costs ~2 Binder transactions a second rather than 40;
//   * backpressure (rule 4) — at most `MAX_INFLIGHT_TOKEN_BATCHES` batches may
//     be outstanding toward a client, and the OLDEST is shed first. A wedged
//     client must cost the service bounded memory, and the client must be told
//     exactly how many pieces it missed through `onTokens(…, dropped)`.
//
// The clock is injected so the tests assert on the rule rather than on wall
// time; the real worker passes `System::nanoTime`.

package app.skein.inference.service

import app.skein.ipc.TransportRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenBatcherTest {
    private val sent = mutableListOf<TokenBatch>()
    private var now = 0L
    private var inFlight = 0

    private fun batcher() =
        TokenBatcher(
            nowNanos = { now },
            inFlightBatches = { inFlight },
            emit = { batch -> sent += batch },
        )

    private fun advanceMillis(millis: Long) {
        now += millis * 1_000_000L
    }

    // ------------------------------------------------------------- batching

    @Test
    fun `a single token does not flush immediately`() {
        batcher().offer("a", 1)

        assertTrue(sent.isEmpty())
    }

    @Test
    fun `sixteen tokens flush`() {
        val batcher = batcher()
        repeat(16) { batcher.offer("a", it) }

        assertEquals(1, sent.size)
    }

    @Test
    fun `the flushed batch carries every piece in order`() {
        val batcher = batcher()
        repeat(16) { batcher.offer("p$it", it) }

        assertEquals((0 until 16).map { "p$it" }, sent.single().pieces.toList())
    }

    @Test
    fun `the flushed batch carries every id in order`() {
        val batcher = batcher()
        repeat(16) { batcher.offer("p", it) }

        assertEquals((0 until 16).toList(), sent.single().ids.toList())
    }

    @Test
    fun `fifteen tokens do not flush on count`() {
        val batcher = batcher()
        repeat(15) { batcher.offer("a", it) }

        assertTrue(sent.isEmpty())
    }

    @Test
    fun `twenty milliseconds flush a partial batch`() {
        val batcher = batcher()
        batcher.offer("a", 1)
        advanceMillis(20)
        batcher.offer("b", 2)

        assertEquals(1, sent.size)
    }

    @Test
    fun `nineteen milliseconds do not flush`() {
        val batcher = batcher()
        batcher.offer("a", 1)
        advanceMillis(19)
        batcher.offer("b", 2)

        assertTrue(sent.isEmpty())
    }

    @Test
    fun `flush sends whatever is buffered`() {
        val batcher = batcher()
        batcher.offer("a", 1)
        batcher.flush()

        assertEquals(listOf("a"), sent.single().pieces.toList())
    }

    @Test
    fun `flush on an empty buffer sends nothing`() {
        batcher().flush()

        assertTrue(sent.isEmpty())
    }

    @Test
    fun `flush is idempotent`() {
        val batcher = batcher()
        batcher.offer("a", 1)
        batcher.flush()
        batcher.flush()

        assertEquals(1, sent.size)
    }

    @Test
    fun `a batch at the byte ceiling flushes early`() {
        val batcher = batcher()
        // 8190 chars * 2 + 4 = 16384 bytes exact (TOKEN_BATCH_MAX_BYTES).
        val maxFit = "x".repeat(8190)

        batcher.offer(maxFit, 1)

        assertEquals(1, sent.size)
        assertEquals(listOf(maxFit), sent.single().pieces.toList())
        assertEquals(0, sent.single().dropped)
    }

    @Test
    fun `offer flushes buffered tokens before appending when incoming token would exceed max bytes`() {
        val batcher = batcher()
        // 8188 chars * 2 + 4 = 16380 bytes (< 16384); next 1-char token adds 6 bytes -> 16386 > 16384.
        val nearFull = "x".repeat(8188)
        batcher.offer(nearFull, 1)
        assertTrue(sent.isEmpty())

        batcher.offer("a", 2)

        assertEquals(1, sent.size)
        assertEquals(listOf(nearFull), sent[0].pieces.toList())
        assertEquals(listOf(1), sent[0].ids.toList())

        batcher.flush()
        assertEquals(2, sent.size)
        assertEquals(listOf("a"), sent[1].pieces.toList())
        assertEquals(listOf(2), sent[1].ids.toList())
    }

    @Test
    fun `offer keeps incoming token in current batch when total lands exactly on max bytes`() {
        val batcher = batcher()
        // 8187 chars * 2 + 4 = 16378 bytes; next 1-char token adds 6 bytes -> 16384 exact.
        val almostFull = "x".repeat(8187)
        batcher.offer(almostFull, 1)
        assertTrue(sent.isEmpty())

        batcher.offer("a", 2)

        assertEquals(1, sent.size)
        assertEquals(listOf(almostFull, "a"), sent.single().pieces.toList())
        assertEquals(listOf(1, 2), sent.single().ids.toList())
    }

    @Test
    fun `offer flushes buffered batch and sheds oversized 8191-char token without exceeding max bytes`() {
        val batcher = batcher()
        // 8191 chars * 2 + 4 = 16386 bytes > 16384 (TOKEN_BATCH_MAX_BYTES).
        val oversized = "y".repeat(8191)
        batcher.offer("first", 1)

        batcher.offer(oversized, 2)
        batcher.offer("after", 3)
        batcher.finish()

        assertEquals(2, sent.size)
        assertEquals(listOf("first"), sent[0].pieces.toList())
        assertEquals(0, sent[0].dropped)
        assertEquals(listOf("after"), sent[1].pieces.toList())
        assertEquals(1, sent[1].dropped)
        for (batch in sent) {
            val batchBytes = batch.pieces.sumOf { it.length.toLong() * 2L + 4L }
            assertTrue("batch exceeded 16 KiB: $batchBytes", batchBytes <= TransportRules.TOKEN_BATCH_MAX_BYTES)
        }
    }

    @Test
    fun `oversized 8191-char standalone token is shed and reported on finish`() {
        val batcher = batcher()
        val oversized = "y".repeat(8191)

        batcher.offer(oversized, 1)
        assertTrue(sent.isEmpty())
        assertEquals(1, batcher.droppedPieces)

        batcher.finish()

        assertEquals(1, sent.size)
        assertTrue(sent.single().pieces.isEmpty())
        assertEquals(1, sent.single().dropped)
        assertEquals(0, batcher.droppedPieces)
    }

    @Test
    fun `finish does not exceed in-flight ceiling when all slots remain occupied`() {
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES
        val batcher =
            TokenBatcher(
                nowNanos = { now },
                inFlightBatches = { inFlight },
                emit = { batch ->
                    sent += batch
                    inFlight++
                },
            )

        repeat(16) { batcher.offer("a", it) }
        assertFalse(batcher.finish())

        assertTrue(sent.isEmpty())
        assertEquals(TransportRules.MAX_INFLIGHT_TOKEN_BATCHES, inFlight)
        assertEquals(16, batcher.droppedPieces)
    }

    @Test
    fun `legacy three-arg finish returns false when saturated after preflush and true once a slot opens`() {
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES - 1
        val batcher =
            TokenBatcher(
                nowNanos = { now },
                inFlightBatches = { inFlight },
                emit = { batch ->
                    sent += batch
                    inFlight++
                },
            )
        val nearFull = "x".repeat(8188)

        batcher.offer(nearFull, 1)
        batcher.offer("a", 2)

        assertFalse(batcher.finish())
        assertEquals(1, sent.size)
        assertEquals(listOf(nearFull), sent.single().pieces.toList())
        assertEquals(TransportRules.MAX_INFLIGHT_TOKEN_BATCHES, inFlight)
        assertEquals(1, batcher.droppedPieces)

        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES - 1
        assertTrue(batcher.finish())
        assertEquals(2, sent.size)
        assertTrue(sent.last().pieces.isEmpty())
        assertEquals(1, sent.last().dropped)
        assertEquals(TransportRules.MAX_INFLIGHT_TOKEN_BATCHES, inFlight)
        assertEquals(0, batcher.droppedPieces)
        assertEquals(0, batcher.drainDroppedPieces())
    }

    @Test
    fun `drainDroppedPieces returns remaining count and clears it idempotently`() {
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES
        val batcher = batcher()
        repeat(4) { batcher.offer("a", it) }

        assertFalse(batcher.finish())
        assertEquals(4, batcher.drainDroppedPieces())
        assertEquals(0, batcher.droppedPieces)
        assertEquals(0, batcher.drainDroppedPieces())
    }

    @Test
    fun `finish reports previously shed pieces once a slot opens under the ceiling`() {
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES
        val batcher =
            TokenBatcher(
                nowNanos = { now },
                inFlightBatches = { inFlight },
                emit = { batch ->
                    sent += batch
                    inFlight++
                },
            )

        repeat(16) { batcher.offer("a", it) }
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES - 1
        assertTrue(batcher.finish())

        assertEquals(1, sent.size)
        assertTrue(sent.single().pieces.isEmpty())
        assertTrue(sent.single().ids.isEmpty())
        assertEquals(16, sent.single().dropped)
        assertEquals(TransportRules.MAX_INFLIGHT_TOKEN_BATCHES, inFlight)
        assertEquals(0, batcher.droppedPieces)
    }

    @Test
    fun `finish emits no extra batch when no pieces were dropped`() {
        val batcher = batcher()
        batcher.offer("a", 1)

        batcher.finish()

        assertEquals(1, sent.size)
        assertEquals(listOf("a"), sent.single().pieces.toList())
        assertEquals(0, sent.single().dropped)
    }

    @Test
    fun `bounded dispatcher evicts oldest across repeated waves without losing dropped accounting`() {
        val queue = ArrayDeque<() -> Unit>()
        val stalledRunner =
            object : TaskRunner {
                override fun post(block: () -> Unit) {
                    queue.addLast(block)
                }

                override fun <T> submitBlocking(block: () -> T): T = block()

                override fun clearPending() = queue.clear()

                override fun shutdown() = Unit
            }
        val dispatcher = CallbackDispatcher(stalledRunner)
        val batcher =
            TokenBatcher.withBoundedDelivery(nowNanos = { now }) { batch ->
                dispatcher.deliverTokens(generationId = 7L, batch = batch) { delivered -> sent += delivered }
            }

        // 17 full batches (272 tokens) force evictions of batches that already carry dropped > 0.
        val totalBatches = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES * 2 + 1
        val totalTokens = totalBatches * TransportRules.TOKEN_BATCH_MAX_TOKENS
        repeat(totalTokens) { idx ->
            batcher.offer("p$idx", idx)
            assertTrue(dispatcher.inFlight <= TransportRules.MAX_INFLIGHT_TOKEN_BATCHES)
        }
        assertTrue(batcher.finish())

        assertEquals(TransportRules.MAX_INFLIGHT_TOKEN_BATCHES, dispatcher.inFlight)
        assertEquals(TransportRules.MAX_INFLIGHT_TOKEN_BATCHES, queue.size)
        assertEquals(0, batcher.droppedPieces)

        while (queue.isNotEmpty()) queue.removeFirst().invoke()

        assertEquals(TransportRules.MAX_INFLIGHT_TOKEN_BATCHES, sent.size)
        val deliveredPieces = sent.sumOf { it.pieces.size }
        val reportedDropped = sent.sumOf { it.dropped }
        assertEquals(totalTokens, deliveredPieces + reportedDropped)
        assertEquals(
            (totalBatches - TransportRules.MAX_INFLIGHT_TOKEN_BATCHES) * TransportRules.TOKEN_BATCH_MAX_TOKENS,
            reportedDropped,
        )
        assertEquals("p${totalTokens - 1}", sent.last().pieces.last())
    }

    @Test
    fun `two stalled heavy generations stay within eight in-flight batches without leaking drops across generations`() {
        val queue = ArrayDeque<() -> Unit>()
        val stalledRunner =
            object : TaskRunner {
                override fun post(block: () -> Unit) {
                    queue.addLast(block)
                }

                override fun <T> submitBlocking(block: () -> T): T = block()

                override fun clearPending() = queue.clear()

                override fun shutdown() = Unit
            }
        val dispatcher = CallbackDispatcher(stalledRunner)
        val sentGen1 = mutableListOf<TokenBatch>()
        val sentGen2 = mutableListOf<TokenBatch>()
        val tokensPerGen = (TransportRules.MAX_INFLIGHT_TOKEN_BATCHES + 1) * TransportRules.TOKEN_BATCH_MAX_TOKENS + 1

        val batcher1 =
            TokenBatcher.withBoundedDelivery(nowNanos = { now }) { batch ->
                dispatcher.deliverTokens(generationId = 1L, batch = batch) { delivered -> sentGen1 += delivered }
            }
        repeat(tokensPerGen) { idx ->
            batcher1.offer("g1-$idx", idx)
            assertTrue(dispatcher.inFlight <= TransportRules.MAX_INFLIGHT_TOKEN_BATCHES)
        }
        assertTrue(batcher1.finish())
        dispatcher.deliverControl {}
        assertEquals(TransportRules.MAX_INFLIGHT_TOKEN_BATCHES, dispatcher.inFlight)

        val batcher2 =
            TokenBatcher.withBoundedDelivery(nowNanos = { now }) { batch ->
                dispatcher.deliverTokens(generationId = 2L, batch = batch) { delivered -> sentGen2 += delivered }
            }
        repeat(tokensPerGen) { idx ->
            batcher2.offer("g2-$idx", idx)
            assertTrue(dispatcher.inFlight <= TransportRules.MAX_INFLIGHT_TOKEN_BATCHES)
        }
        assertTrue(batcher2.finish())
        dispatcher.deliverControl {}
        assertEquals(TransportRules.MAX_INFLIGHT_TOKEN_BATCHES, dispatcher.inFlight)

        while (queue.isNotEmpty()) queue.removeFirst().invoke()

        assertEquals(0, dispatcher.inFlight)
        assertEquals(tokensPerGen, sentGen1.sumOf { it.pieces.size } + sentGen1.sumOf { it.dropped })
        assertEquals(tokensPerGen, sentGen2.sumOf { it.pieces.size } + sentGen2.sumOf { it.dropped })
        assertTrue(sentGen1.flatMap { it.pieces.toList() }.all { it.startsWith("g1-") })
        assertTrue(sentGen2.flatMap { it.pieces.toList() }.all { it.startsWith("g2-") })
    }

    // -------------------------------------------------------- backpressure

    @Test
    fun `a batch is dropped when the client is at the in-flight ceiling`() {
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES
        val batcher = batcher()

        repeat(16) { batcher.offer("a", it) }

        assertTrue(sent.isEmpty())
    }

    @Test
    fun `dropped pieces are counted`() {
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES
        val batcher = batcher()
        repeat(16) { batcher.offer("a", it) }

        assertEquals(16, batcher.droppedPieces)
    }

    @Test
    fun `the next delivered batch reports everything dropped before it`() {
        val batcher = batcher()
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES
        repeat(16) { batcher.offer("a", it) }
        inFlight = 0
        repeat(16) { batcher.offer("b", it) }

        assertEquals(16, sent.single().dropped)
    }

    @Test
    fun `the dropped counter resets once reported`() {
        val batcher = batcher()
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES
        repeat(16) { batcher.offer("a", it) }
        inFlight = 0
        repeat(16) { batcher.offer("b", it) }
        repeat(16) { batcher.offer("c", it) }

        assertEquals(0, sent.last().dropped)
    }

    @Test
    fun `a delivered batch reports zero dropped when nothing was shed`() {
        val batcher = batcher()
        repeat(16) { batcher.offer("a", it) }

        assertEquals(0, sent.single().dropped)
    }

    @Test
    fun `one under the ceiling still delivers`() {
        inFlight = TransportRules.MAX_INFLIGHT_TOKEN_BATCHES - 1
        val batcher = batcher()

        repeat(16) { batcher.offer("a", it) }

        assertEquals(1, sent.size)
    }
}
