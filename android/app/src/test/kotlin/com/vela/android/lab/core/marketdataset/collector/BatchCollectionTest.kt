package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** 3.a.7: the session's handling of a batch writer, with storage free doubles. "market:N" is a frame of N receipts. */
class BatchCollectionTest {
    private class Batching(override val maxBatchReceipts: Int = 8,
        private val delegate: FakeEvidenceWriter = FakeEvidenceWriter()) : BatchEvidenceWriter, ValidatedEvidenceWriter by delegate {
        val batches = mutableListOf<List<Int>>()
        var answer: ((Long, List<EvidenceDelivery>) -> List<EvidenceWriteResult?>)? = null

        override fun writeBatch(session: IngestSessionId, firstSequence: IngestSequence,
            deliveries: List<EvidenceDelivery>): List<EvidenceWriteResult?> {
            batches += deliveries.map { it.inputOrdinal }
            answer?.let { return it(firstSequence.value, deliveries) }
            var next = firstSequence.value
            return deliveries.map { delivery -> committed(session, next, count(delivery.text), delivery.availableAt)
                .also { next += count(delivery.text) } }
        }

        fun count(text: String) = text.substringAfter(':', "1").toInt()
        fun committed(session: IngestSessionId, first: Long, count: Int, availableAt: MarketTimestamp) =
            EvidenceWriteResult.Committed(List(count) {
                AcknowledgedReceipt(IngestPosition(session, IngestSequence(first + it)), "SPY", RawMarketEventType.BAR,
                    stamp(0), availableAt, AcknowledgedKind.DUPLICATE_BAR)
            })
    }

    private val limits = CollectorLimits(batched = true, maxQueuedFrames = 128)

    private fun session(writer: Batching) = OfflineMarketCollector(writer, limits).active()

    private fun OfflineCollectorSession.offerAll(vararg texts: String) = texts.forEachIndexed { index, text ->
        assertEquals(CollectorOfferStatus.QUEUED, offer(input(text, 60L + index)).status)
    }

    @Test fun `deliveries are written together up to the receipt bound, in order`() {
        val writer = Batching(maxBatchReceipts = 8)
        val session = session(writer)
        session.offerAll("market:3", "market:3", "market:3", "control", "market:2", "market:8", "market:1")
        val first = session.processBatch(100)
        assertEquals(listOf(listOf(0, 1)), writer.batches, "the third frame would exceed eight receipts")
        assertEquals(0L, session.snapshot().counters.controlFrames)
        assertEquals(listOf(0L, 1L), first.map { it.ordinal })
        assertEquals(listOf(0L, 3L), first.map { it.firstSequence })
        session.drain()
        // The control frame is decided only once the frame ahead of it is committed.
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(4), listOf(5), listOf(6)), writer.batches)
        assertEquals(20L, session.snapshot().nextSequence)
        assertEquals(1L, session.snapshot().counters.controlFrames)
        session.assertBalanced()
    }

    @Test fun `a refused delivery takes no sequence and the rest of the batch continues`() {
        val writer = Batching()
        val session = session(writer)
        writer.answer = { first, deliveries -> listOf(writer.committed(IngestSessionId("S1"), first, 1, deliveries[0].availableAt),
            EvidenceWriteResult.Rejected(EvidenceRejection.UNRESOLVED_PARENT),
            writer.committed(IngestSessionId("S1"), first + 1, 1, deliveries[2].availableAt)) }
        session.offerAll("market", "market", "market")
        val results = session.processBatch(10)
        assertEquals(listOf(CollectorFrameDisposition.COMMITTED, CollectorFrameDisposition.REJECTED,
            CollectorFrameDisposition.COMMITTED), results.map { it.disposition })
        assertEquals(listOf(0L, null, 1L), results.map { it.firstSequence })
        session.assertBalanced()
    }

    @Test fun `an unknown batch outcome makes every accepted delivery unconfirmed and discards the rest`() {
        val writer = Batching(maxBatchReceipts = 2)
        val session = session(writer)
        writer.answer = { _, deliveries -> deliveries.map { EvidenceWriteResult.Unconfirmed } }
        session.offerAll("market", "market", "market")
        val results = session.processBatch(10)
        assertEquals(List(2) { CollectorFrameDisposition.UNCONFIRMED }, results.map { it.disposition })
        val counters = session.snapshot().counters
        assertEquals(2L, counters.unconfirmedFrames); assertEquals(1L, counters.discardedFrames)
        assertEquals(0L, counters.committedFrames); assertEquals(0L, session.snapshot().nextSequence)
        assertEquals(QualityReason.PERSISTENCE_UNCONFIRMED, session.reconciliationBarrier?.reason)
        session.assertBalanced()
    }

    @Test fun `unattempted deliveries return to the head of the queue, or are discarded when the session ended`() {
        for (ends in listOf(false, true)) {
            val writer = Batching()
            val session = session(writer)
            var calls = 0
            writer.answer = { first, deliveries ->
                if (calls++ == 0) listOf(
                    EvidenceWriteResult.Rejected(if (ends) EvidenceRejection.SESSION_SEQUENCE_CONFLICT
                        else EvidenceRejection.INVALID_INPUT),
                    null, null)
                else deliveries.mapIndexed { index, delivery ->
                    writer.committed(IngestSessionId("S1"), first + index, 1, delivery.availableAt)
                }
            }
            session.offerAll("market", "market", "market")
            session.processBatch(10)
            if (ends) {
                assertEquals(CollectorState.FAILED, session.state)
                assertEquals(2L, session.snapshot().counters.discardedFrames)
            } else {
                assertEquals(2, session.snapshot().pendingFrames)
                session.processBatch(10)
                assertEquals(listOf(listOf(0, 1, 2), listOf(1, 2)), writer.batches, "order is preserved")
                assertEquals(2L, session.snapshot().nextSequence)
            }
            session.assertBalanced()
        }
    }

    @Test fun `an answer that does not account for every delivery claims nothing`() {
        for (answer in listOf<(Long, Batching, List<EvidenceDelivery>) -> List<EvidenceWriteResult?>>(
            { _, _, _ -> emptyList() },
            { first, writer, d -> d.map { writer.committed(IngestSessionId("S1"), first, 1, it.availableAt) } },
            { first, writer, d -> d.mapIndexed { i, it -> writer.committed(IngestSessionId("S1"), first + i + 1, 1, it.availableAt) } })) {
            val writer = Batching()
            val session = session(writer)
            writer.answer = { first, deliveries -> answer(first, writer, deliveries) }
            session.offerAll("market", "market")
            val results = session.processBatch(10)
            assertEquals(CollectorFrameDisposition.UNCONFIRMED, results.last().disposition, "$results")
            assertNotNull(session.reconciliationBarrier)
            session.assertBalanced()
        }
    }

    @Test fun `a frame whose decision depends on uncommitted ones waits for them`() {
        val writer = Batching(maxBatchReceipts = 8)
        val session = session(writer)
        // The others declare an earlier availability than the first, which is not committed when they are taken.
        assertEquals(CollectorOfferStatus.QUEUED, session.offer(input("market", 200)).status)
        assertEquals(CollectorOfferStatus.QUEUED, session.offer(input("control", 100)).status)
        assertEquals(CollectorOfferStatus.QUEUED, session.offer(input("market", 150)).status)
        val results = session.drain()
        assertEquals(listOf(CollectorFrameDisposition.COMMITTED, CollectorFrameDisposition.REJECTED,
            CollectorFrameDisposition.REJECTED), results.map { it.disposition })
        assertEquals(List(2) { QualityReason.AVAILABILITY_CLOCK_REGRESSION }, results.drop(1).map { it.reason })
        assertEquals(listOf(listOf(0)), writer.batches)
        session.assertBalanced()
    }

    @Test fun `batched limits raise only what a batched session may hold`() {
        for (build in listOf<() -> CollectorLimits>({ CollectorLimits(maxQueuedFrames = 65) },
            { CollectorLimits(batched = true, maxQueuedFrames = 513) }, { CollectorLimits(batched = true, maxRecordedEvents = 16_385) },
            { CollectorLimits(batched = true, maxAcceptedReceipts = 32_769) },
            { CollectorLimits(batched = true, maxQueuedChars = 1_048_577) })) {
            assertThrows(IllegalArgumentException::class.java) { build() }
        }
        assertEquals(CollectorLimits(), CollectorLimits(batched = false))
        CollectorLimits(batched = true, maxQueuedFrames = 512, maxRecordedEvents = 16_384, maxAcceptedReceipts = 32_768)
    }
}
