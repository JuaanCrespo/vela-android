package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.DatasetQualityStatus
import com.vela.android.lab.core.marketdataset.quality.QualityLimitation
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 3.a.7, audit finding N12: a JVM error escaping any part of processing never leaves a session that reads healthy. The
 * errors are thrown by test doubles; no memory or stack is exhausted.
 */
class ProcessingAbortTest {
    /** Delegates to the storage free double, throwing where asked. */
    private class Failing(private val delegate: FakeEvidenceWriter = FakeEvidenceWriter()) : ValidatedEvidenceWriter by delegate {
        var inspectError: (() -> Throwable)? = null
        var writeError: (() -> Throwable)? = null
        var availabilityError: (() -> Throwable)? = null
        var inspectOn = Int.MAX_VALUE
        private var inspected = 0
        override fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp): FrameInspection {
            if (++inspected >= inspectOn) inspectError?.let { throw it() }
            return delegate.inspect(text, receivedAt, availableAt)
        }
        override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
            receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult {
            writeError?.let { throw it() }
            return delegate.write(session, firstSequence, inputOrdinal, text, receivedAt, availableAt)
        }
        override fun sessionAvailability(session: IngestSessionId): SessionAvailability {
            availabilityError?.let { throw it() }
            return delegate.sessionAvailability(session)
        }
    }

    /** barrier: the first thing that established that nothing more may be written. */
    private fun assertAborted(collector: OfflineMarketCollector, session: OfflineCollectorSession, context: String,
        barrier: QualityReason = QualityReason.PROCESSING_ABORTED) {
        val snapshot = session.snapshot()
        assertTrue(snapshot.processingAborted, context)
        assertEquals(CollectorState.FAILED, session.state, context)
        val report = session.currentQualityReport()
        assertEquals(DatasetQualityStatus.UNKNOWN, report.status, "$context: ${report.status}")
        assertNull(report.persisted, context); assertNull(report.observed, context); assertTrue(report.coverage.isEmpty())
        assertTrue(QualityLimitation.PROCESSING_ABORTED in report.limitations, context)
        assertTrue(report.issues.any { it.reason == QualityReason.PROCESSING_ABORTED }, context)
        assertEquals(DatasetQualityStatus.UNKNOWN, session.qualityReport(stamp(1_000)).status, context)
        assertEquals(barrier, collector.reconciliationBarrier?.reason, context)
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
            collector.start(request("NEXT"), stamp(90)), context)
        assertNull(session.processNext(), context)
        assertEquals(CollectorOfferStatus.NOT_COLLECTING, session.offer(input("market", 91)).status, context)
        session.assertBalanced()
    }

    @Test fun `N12 reproduction an inspection error never leaves a healthy report`() {
        val writer = Failing()
        writer.inspectError = { StackOverflowError("controlled") }
        writer.inspectOn = 2
        val collector = OfflineMarketCollector(writer)
        val session = collector.active()
        session.offer(input("market", 60)); session.offer(input("market", 61))
        assertEquals(CollectorFrameDisposition.COMMITTED, session.processNext()!!.disposition)
        val before = session.observationBoundary()
        val earlier = session.currentQualityReport(before)
        assertThrows(StackOverflowError::class.java) { session.processNext() }
        // The audited code stopped here as COMPLETE_WITHIN_OBSERVED_SCOPE with 2 offered and 1 committed.
        session.stop(stamp(70))
        assertAborted(collector, session, "inspection")
        val counters = session.snapshot().counters
        assertEquals(1L, counters.committedFrames); assertEquals(1L, counters.abortedFrames)
        assertEquals(earlier, session.currentQualityReport(before), "an earlier boundary still reads as it did")
        println("N12_ABORT status=${session.currentQualityReport().status} offered=${counters.offered} " +
            "committed=${counters.committedFrames} aborted=${counters.abortedFrames}")
    }

    @Test fun `any error escaping inspection, writing, the clock or completion fails closed and reaches the caller`() {
        val errors = listOf<() -> Throwable>({ StackOverflowError() }, { OutOfMemoryError("controlled, not real") },
            { InternalError() }, { AssertionError() }, { NoClassDefFoundError() }, { java.io.IOException("checked") })
        for (error in errors) {
            val name = error().javaClass.simpleName
            for (point in listOf("inspect", "write", "completion", "clock")) {
                val writer = Failing()
                var clockFails = false
                val admission = TimeAdmission(ClockAdmissionPolicy(1, 1_000_000_000, 86_400_000_000_000,
                    1_000_000_000_000, 1_000_000_000, 0),
                    { if (clockFails) throw error() else TrustedTimeSample(stamp(60), 0, 0) }, { 0L })
                val collector = OfflineMarketCollector(writer, CollectorLimits(), admission)
                val session = collector.active()
                if (point != "clock") session.offer(input("market", 60))
                val action: () -> Unit = when (point) {
                    "inspect" -> { { writer.inspectError = error; writer.inspectOn = 1; session.processNext() } }
                    "write" -> { { writer.writeError = error; session.processNext() } }
                    "completion" -> { { session.processNext(); writer.availabilityError = error; session.stop(stamp(61)) } }
                    else -> { { clockFails = true; session.offer(input("market", 60)) } }
                }
                val thrown = assertThrows(error().javaClass) { action() }
                assertNotNull(thrown, "$name $point")
                writer.availabilityError = null; clockFails = false
                // A write that threw left an unknown outcome behind, which is what bars the collector first.
                assertAborted(collector, session, "$name at $point", if (point == "write")
                    QualityReason.PERSISTENCE_UNCONFIRMED else QualityReason.PROCESSING_ABORTED)
                if (point == "write") assertEquals(1L, session.snapshot().counters.unconfirmedFrames,
                    "$name: what the write stored is unknown")
            }
        }
    }

    @Test fun `an error while a session is being admitted closes the collector`() {
        for (error in listOf<() -> Throwable>({ OutOfMemoryError("controlled, not real") }, { StackOverflowError() })) {
            val writer = Failing()
            val collector = OfflineMarketCollector(writer)
            writer.availabilityError = error
            assertThrows(error().javaClass) { collector.start(request("S1"), stamp(0)) }
            writer.availabilityError = null
            assertEquals(QualityReason.PROCESSING_ABORTED, collector.reconciliationBarrier?.reason)
            assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
                collector.start(request("S2"), stamp(1)))
            assertTrue(collector.sessions.isEmpty())
        }
    }

    @Test fun `an ordinary exception from inspection stays a refused unreadable delivery`() {
        val writer = Failing()
        writer.inspectError = { IllegalStateException("ordinary") }
        writer.inspectOn = 1
        val collector = OfflineMarketCollector(writer)
        val session = collector.active()
        session.offer(input("market", 60))
        assertEquals(QualityReason.UNREADABLE_FRAME, session.processNext()!!.reason)
        assertEquals(CollectorState.FAILED, session.state)
        assertFalse(session.snapshot().processingAborted)
        assertNull(collector.reconciliationBarrier)
    }
}
