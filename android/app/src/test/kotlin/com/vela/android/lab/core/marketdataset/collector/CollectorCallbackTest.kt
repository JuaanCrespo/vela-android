package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.7, audit finding N15: a writer, or a clock, that calls back into the collector, on its own thread or on another
 * one it waits for, never deadlocks it, and no such call admits unsafe work. Every wait is bounded: a deadlock fails.
 * Threads are daemons, so a failing run does not hang the build.
 */
class CollectorCallbackTest {
    @TempDir lateinit var temp: Path
    private val stores = mutableListOf<MarketDatasetStore>()

    @AfterEach fun close() = stores.forEach { it.close() }

    private fun worker(block: () -> Unit): Thread = thread(isDaemon = true, block = block)
    private fun Thread.completes(what: String) {
        join(10_000)
        assertFalse(isAlive, "$what did not finish: deadlock")
    }

    private class CallbackWriter : ValidatedEvidenceWriter {
        override val config = iexConfig
        val writes = AtomicInteger()
        var onWrite: () -> Unit = {}
        var onInspect: () -> Unit = {}
        var onAvailability: () -> Unit = {}
        var outcome: (IngestSessionId, IngestSequence, MarketTimestamp) -> EvidenceWriteResult =
            { _, _, _ -> EvidenceWriteResult.Unconfirmed }

        override fun sessionAvailability(session: IngestSessionId): SessionAvailability {
            onAvailability()
            return SessionAvailability.UNUSED
        }
        override fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp): FrameInspection {
            onInspect()
            return FrameInspection(listOf(InspectedElement.Market("SPY", RawMarketEventType.BAR, stamp(0))))
        }
        override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
            receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult {
            writes.incrementAndGet()
            onWrite()
            return outcome(session, firstSequence, availableAt)
        }
    }

    private fun committed(session: IngestSessionId, first: IngestSequence, availableAt: MarketTimestamp) =
        EvidenceWriteResult.Committed(listOf(AcknowledgedReceipt(IngestPosition(session, first), "SPY",
            RawMarketEventType.BAR, stamp(0), availableAt, AcknowledgedKind.DUPLICATE_BAR)))

    /** Every public call of the collector and its session. */
    private fun calls(collector: OfflineMarketCollector, session: OfflineCollectorSession) = linkedMapOf<String, () -> Any?>(
        "start" to { collector.start(request("OTHER"), stamp(90)) },
        "state" to { collector.state },
        "sessions" to { collector.sessions.size },
        "reconciliationBarrier" to { collector.reconciliationBarrier?.reason },
        "session.state" to { session.state },
        "session.barrier" to { session.reconciliationBarrier?.reason },
        "snapshot" to { session.snapshot().pendingFrames },
        "report" to { session.currentQualityReport().status },
        "boundary" to { session.observationBoundary().through },
        "historical report" to { session.qualityReport(stamp(60)).status },
        "offer" to { session.offer(input("x", 61)).status },
        "processNext" to { session.processNext() },
        "processBatch" to { session.processBatch(4).size },
        "drain" to { session.drain().size },
        "connectionLost" to { session.connectionLost(stamp(62)) },
        "recover" to { session.recover(stamp(63)) },
        "requestStop" to { session.requestStop(stamp(64)) },
        "completeStop" to { session.completeStop(stamp(64)) },
        "stop" to { session.stop(stamp(64)).transition },
    )

    /** The audit's reproduction: the writer calls back while a second thread asks for a session. */
    @Test fun `N15 reproduction a writer that calls back while another thread starts does not deadlock`() {
        for (call in listOf("start", "state", "sessions", "reconciliationBarrier", "stop")) {
            val writer = CallbackWriter()
            val collector = OfflineMarketCollector(writer)
            val session = collector.active(request("S1"))
            val inside = CountDownLatch(1)
            var otherStarted: CollectorStart? = null
            val other = worker {
                inside.await(10, TimeUnit.SECONDS)
                otherStarted = collector.start(request("S2"), stamp(62))
            }
            var answer: Any? = Unit
            writer.onWrite = {
                inside.countDown()
                // In the audited code the other start now holds the collector and waits for this session.
                val deadline = System.nanoTime() + 2_000_000_000L
                while (other.isAlive && other.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
                answer = calls(collector, session).getValue(call)()
            }
            session.offer(input("x", 60))
            val delivery = worker { session.processNext() }
            delivery.completes("$call: the delivery")
            other.completes("$call: the concurrent start")
            assertNotEquals(Unit, answer, call)
            assertFalse(otherStarted is CollectorStart.Started, "$call admitted a session during a write")
            assertEquals(1, writer.writes.get(), call)
            assertEquals(QualityReason.PERSISTENCE_UNCONFIRMED, collector.reconciliationBarrier?.reason, call)
            println("N15_CALLBACK call=$call completed=true")
        }
    }

    @Test fun `every call made from another thread the writer waits for returns during the write`() {
        val names = calls(OfflineMarketCollector(CallbackWriter()),
            OfflineMarketCollector(CallbackWriter()).active(request("x"))).keys
        for (call in names) {
            val writer = CallbackWriter()
            val collector = OfflineMarketCollector(writer)
            val session = collector.active(request("S1"))
            var answered = false
            var started: Any? = null
            writer.onWrite = {
                writer.onWrite = {}
                val callback = worker {
                    started = calls(collector, session).getValue(call)()
                    answered = true
                }
                // The writer waits for the other thread, which the earlier locking made impossible.
                callback.completes("$call from another thread")
            }
            session.offer(input("x", 60))
            worker { session.processNext() }.completes("$call: the delivery")
            assertTrue(answered, call)
            if (call == "start") assertEquals(CollectorStart.Rejected(CollectorStartRejection.ACTIVE_SESSION), started)
            assertEquals(1, writer.writes.get(), "$call: no second write")
            assertEquals(1, collector.sessions.size, call)
            assertEquals(QualityReason.PERSISTENCE_UNCONFIRMED, collector.reconciliationBarrier?.reason, call)
            assertEquals(1, session.snapshot().counters.unconfirmedFrames, call)
            session.assertBalanced()
        }
    }

    @Test fun `callbacks from inspection, from the question at start and at completion do not deadlock`() {
        for (point in listOf("inspect", "start", "completion")) {
            val writer = CallbackWriter()
            writer.outcome = ::committed
            val collector = OfflineMarketCollector(writer)
            var calledBack = 0
            lateinit var session: OfflineCollectorSession
            val callback = {
                if (calledBack++ == 0) {
                    val other = worker {
                        collector.state; collector.sessions; collector.reconciliationBarrier
                        if (point != "start") { session.state; session.snapshot(); session.currentQualityReport() }
                        assertFalse(collector.start(request("INNER"), stamp(1)) is CollectorStart.Started)
                    }
                    other.completes("$point callback")
                }
            }
            if (point == "start") writer.onAvailability = callback
            session = collector.active(request("S1"))
            if (point == "inspect") writer.onInspect = callback
            if (point == "completion") writer.onAvailability = callback
            session.offer(input("x", 60))
            worker { session.processNext(); session.stop(stamp(70)) }.completes(point)
            assertTrue(calledBack >= 1, point)
            assertEquals(CollectorState.STOPPED, session.state, point)
            assertEquals(1, collector.sessions.size, point)
        }
    }

    @Test fun `a clock that calls back does not deadlock the collector`() {
        val writer = CallbackWriter()
        writer.outcome = ::committed
        lateinit var collector: OfflineMarketCollector
        var calls = 0
        val source = TrustedTimeSource {
            calls++
            val other = worker { collector.state; collector.sessions.lastOrNull()?.snapshot() }
            other.completes("clock callback")
            TrustedTimeSample(stamp(60), 0, 0)
        }
        val policy = ClockAdmissionPolicy(1, 1_000_000_000, 1_000_000_000_000, 1_000_000_000, 1_000_000_000, 0)
        collector = OfflineMarketCollector(writer, CollectorLimits(), TimeAdmission(policy, source) { 0L })
        worker {
            val session = collector.active(request("S1"))
            session.offer(input("x", 60)); session.processNext(); session.stop(stamp(61))
        }.completes("collection with a calling clock")
        assertTrue(calls >= 3, "$calls")
        assertEquals(CollectorState.STOPPED, collector.state)
    }

    /**
     * A changed contract: such a call used to wait, so the delivery was written before the session ended. It now ends
     * the session at once, and a delivery still being inspected is discarded, certainly never written.
     */
    @Test fun `ending a session during inspection writes nothing of that delivery`() {
        for (call in listOf("interrupt", "fail")) {
            val writer = CallbackWriter()
            val collector = OfflineMarketCollector(writer)
            val session = collector.active(request("S1"))
            var applied: CollectorTransition? = null
            writer.onInspect = {
                if (applied == null) {
                    val other = worker {
                        applied = if (call == "interrupt") session.interrupt(stamp(61)) else session.fail(stamp(61))
                    }
                    other.completes("$call during inspection")
                }
            }
            session.offer(input("x", 60)); session.offer(input("x", 61))
            val result = session.processNext()!!
            assertEquals(CollectorTransition.APPLIED, applied, call)
            assertEquals(CollectorFrameDisposition.REJECTED, result.disposition, call)
            assertEquals(QualityReason.DISCARDED_AT_TERMINATION, result.reason, call)
            assertEquals(0, writer.writes.get(), call)
            assertNull(session.reconciliationBarrier, "nothing was written, so nothing is unknown")
            val counters = session.snapshot().counters
            assertEquals(2L, counters.discardedFrames, call); assertEquals(0L, counters.committedFrames, call)
            assertEquals(0L, session.snapshot().nextSequence, call)
            session.assertBalanced()
            assertTrue(collector.start(request("S2"), stamp(70)) is CollectorStart.Started, call)
        }
    }

    @Test fun `ending a session during a write never turns the write into a rollback`() {
        for (committing in listOf(true, false)) {
            val writer = CallbackWriter()
            if (committing) writer.outcome = ::committed
            val collector = OfflineMarketCollector(writer)
            val session = collector.active(request("S1"))
            writer.onWrite = { assertEquals(CollectorTransition.APPLIED, session.interrupt(stamp(61))) }
            session.offer(input("x", 60)); session.offer(input("x", 61))
            val result = session.processNext()!!
            assertEquals(if (committing) CollectorFrameDisposition.COMMITTED else CollectorFrameDisposition.UNCONFIRMED,
                result.disposition)
            val counters = session.snapshot().counters
            assertEquals(if (committing) 1L else 0L, counters.committedFrames)
            assertEquals(0L, counters.rejectedFrames, "the write in flight is not presented as refused")
            assertEquals(1L, counters.discardedFrames, "the queued delivery was certainly never written")
            assertEquals(1, writer.writes.get())
            session.assertBalanced()
        }
    }

    /** The real connection; the chosen write commits and its acknowledgement is lost. */
    private class LosingConnection(val inner: JdbcMarketConnection) : MarketSqlConnection by inner {
        private var inserted = false
        var lose = true
        override fun execute(sql: String, arguments: List<String?>) {
            inner.execute(sql, arguments)
            if (sql.startsWith("INSERT INTO raw_receipts")) inserted = true
        }
        override fun <T> transaction(block: () -> T): T {
            inserted = false
            val result = inner.transaction(block)
            if (inserted && lose) { lose = false; throw IllegalStateException("injected: committed, acknowledgement lost") }
            return result
        }
    }

    @Test fun `with the real writer a lost acknowledgement stays latched whatever calls back`() {
        val sql = LosingConnection(JdbcMarketConnection(temp.resolve("callback.db")))
        val store = MarketDatasetStore.open(sql, DatasetId("3a7-callback")).also { stores += it }
        val real = StoreBackedEvidenceWriter(store, iexConfig)
        lateinit var collector: OfflineMarketCollector
        val writer = object : ValidatedEvidenceWriter by real {
            override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
                receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult {
                val result = real.write(session, firstSequence, inputOrdinal, text, receivedAt, availableAt)
                worker { collector.start(request("S2"), stamp(62)); collector.sessions.last().stop(stamp(62)) }
                    .completes("callback after the write")
                return result
            }
        }
        collector = OfflineMarketCollector(writer)
        val session = collector.active(request("S1"))
        session.offer(input(minuteBar(0), 60))
        worker { session.processNext() }.completes("delivery")
        assertEquals(QualityReason.PERSISTENCE_UNCONFIRMED, collector.reconciliationBarrier?.reason)
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
            collector.start(request("S3"), stamp(63)))
        assertEquals(1L, sql.inner.count("raw_receipts"))
    }
}
