package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.DatasetQualityStatus
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.6-R3, audit finding N9: the collector barrier holds under concurrent calls, with or without a writer that blocks
 * itself. Every wait is bounded, so a deadlock fails instead of hanging.
 */
class CollectorConcurrencyTest {
    @TempDir lateinit var temp: Path
    private val pool: ExecutorService = Executors.newFixedThreadPool(8)
    private val stores = mutableListOf<MarketDatasetStore>()

    @AfterEach fun close() {
        pool.shutdownNow()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "a thread did not end")
        stores.forEach { it.close() }
    }

    private fun <T> Future<T>.within(what: String): T = try { get(20, TimeUnit.SECONDS) }
    catch (_: java.util.concurrent.TimeoutException) { throw AssertionError("$what did not finish: deadlock or endless wait") }

    /** A writer that breaks its contract: it never blocks itself. Its next outcome is whatever the test sets. */
    private class UnlatchedWriter(var outcome: (IngestSessionId, IngestSequence) -> EvidenceWriteResult =
        { _, _ -> EvidenceWriteResult.Unconfirmed }) : ValidatedEvidenceWriter {
        override val config = iexConfig
        val writes = AtomicInteger()
        val inFlight = AtomicInteger()
        @Volatile var mostInFlight = 0
        var beforeReturn: () -> Unit = {}
        override fun sessionAvailability(session: IngestSessionId) = SessionAvailability.UNUSED
        override fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp) =
            FrameInspection(listOf(InspectedElement.Market("SPY", RawMarketEventType.BAR, stamp(0))))
        override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
            receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult {
            writes.incrementAndGet()
            mostInFlight = maxOf(mostInFlight, inFlight.incrementAndGet())
            try { beforeReturn(); return outcome(session, firstSequence) } finally { inFlight.decrementAndGet() }
        }
    }

    /** Asks for new sessions until the collector answers something other than "a session is active". Bounded. */
    private fun startRepeatedly(collector: OfflineMarketCollector, prefix: String): CollectorStart? {
        repeat(20_000) {
            val start = collector.start(request("$prefix$it"), stamp(61))
            if (start != CollectorStart.Rejected(CollectorStartRejection.ACTIVE_SESSION)) return start
        }
        return null
    }

    @Test fun `N9 reproduction no session starts concurrently with a write that raises the barrier`() {
        var admitted = 0
        val iterations = 6_000
        repeat(iterations) { iteration ->
            val collector = OfflineMarketCollector(UnlatchedWriter())
            val first = collector.active(request("S1"))
            first.offer(input("x", 60))
            // Fresh threads released together: the audit's interleaving, which fails often without serialization.
            val go = CountDownLatch(1)
            var started: CollectorStart? = null
            val starter = thread { go.await(); started = startRepeatedly(collector, "N$iteration-") }
            // The yield lets the starts be under way when the delivery asks for the session.
            val worker = thread { go.await(); Thread.yield(); first.processNext() }
            go.countDown()
            for (running in listOf(worker, starter)) {
                running.join(20_000)
                assertFalse(running.isAlive, "iteration $iteration did not finish: deadlock or endless wait")
            }
            if (started is CollectorStart.Started) admitted++
            assertNotNull(collector.reconciliationBarrier)
        }
        println("N9_CONCURRENT_STARTS iterations=$iterations admittedAfterBarrier=$admitted")
        assertEquals(0, admitted, "sessions admitted after the barrier")
    }

    @Test fun `N9 reproduction a write in flight is never overtaken by a new session`() {
        val writer = UnlatchedWriter()
        val collector = OfflineMarketCollector(writer)
        val first = collector.active(request("S1"))
        var during: CollectorStart? = null
        // A callback from inside the write ends the session and asks for the next one before the outcome is known.
        writer.beforeReturn = {
            first.interrupt(stamp(61))
            during = collector.start(request("S2"), stamp(62))
        }
        first.offer(input("x", 60))
        assertEquals(CollectorFrameDisposition.UNCONFIRMED, first.processNext()!!.disposition)
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.ACTIVE_SESSION), during,
            "a session was admitted while a write was in flight")
        assertEquals(1, collector.sessions.size)
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
            collector.start(request("S3"), stamp(63)))
    }

    @Test fun `N9 reproduction no second delivery starts while a write is in flight`() {
        val writer = UnlatchedWriter()
        val collector = OfflineMarketCollector(writer)
        val first = collector.active(request("S1"))
        var nested: CollectorFrameResult? = null
        writer.beforeReturn = { writer.beforeReturn = {}; nested = first.processNext() }
        first.offer(input("x", 60)); first.offer(input("x", 70))
        first.processNext()
        assertNull(nested, "a delivery was processed inside another write")
        assertEquals(1, writer.writes.get()); assertEquals(1, writer.mostInFlight)
    }

    private fun Thread.finish() { join(20_000); assertFalse(isAlive, "$name did not finish: deadlock or endless wait") }

    /**
     * 3.a.7 (audit finding N15) replaces the earlier rule that such a call waited for the write: waiting on another
     * call is what allowed a writer that calls back to deadlock. Each call now answers at once, while the write is
     * still open, and none of the answers admits a session, asks for a write or presents the outcome as known.
     */
    @Test fun `every call that arrives while a write is in flight answers at once and changes nothing unsafe`() {
        val calls = linkedMapOf<String, (OfflineMarketCollector, OfflineCollectorSession) -> Any?>(
            "start" to { collector, _ -> collector.start(request("S2"), stamp(62)) },
            "delivery" to { _, session -> session.processNext() },
            "stop" to { _, session -> session.stop(stamp(62)).transition },
            "interrupt" to { _, session -> session.interrupt(stamp(62)) },
            "offer" to { _, session -> session.offer(input("x", 63)).status },
            "barrier" to { collector, _ -> collector.reconciliationBarrier?.reason },
        )
        val expected = mapOf<String, Any?>(
            "start" to CollectorStart.Rejected(CollectorStartRejection.ACTIVE_SESSION), "delivery" to null,
            "stop" to CollectorTransition.REJECTED_PENDING_INPUT, "interrupt" to CollectorTransition.APPLIED,
            "offer" to CollectorOfferStatus.QUEUED, "barrier" to null)
        for ((name, call) in calls) {
            val writer = UnlatchedWriter()
            val inside = CountDownLatch(1)
            val release = CountDownLatch(1)
            writer.beforeReturn = { inside.countDown(); assertTrue(release.await(15, TimeUnit.SECONDS)) }
            val collector = OfflineMarketCollector(writer)
            val session = collector.active(request("S1"))
            session.offer(input("x", 60)); session.offer(input("x", 61))
            val worker = thread { session.processNext() }
            assertTrue(inside.await(15, TimeUnit.SECONDS), name)
            var answer: Any? = Unit
            val other = thread { answer = call(collector, session) }
            other.join(10_000)
            assertFalse(other.isAlive, "$name waited for the write in flight")
            assertEquals(expected[name], answer, name)
            assertTrue(worker.isAlive, "$name: the write is still open")
            assertEquals(1, writer.writes.get(), "$name: no other write was asked")
            assertNotEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, session.currentQualityReport().status, name)
            release.countDown()
            worker.finish()
            assertEquals(1, writer.writes.get(), "$name: no other write was asked")
            assertEquals(1, collector.sessions.size, name)
            assertEquals(com.vela.android.lab.core.marketdataset.quality.QualityReason.PERSISTENCE_UNCONFIRMED,
                collector.reconciliationBarrier?.reason, name)
            assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
                collector.start(request("AFTER"), stamp(90)), name)
            assertEquals(DatasetQualityStatus.UNKNOWN, session.currentQualityReport().status, name)
            assertEquals(1, session.snapshot().counters.unconfirmedFrames, name)
            session.assertBalanced()
        }
    }

    @Test fun `simultaneous starts admit exactly one session`() {
        repeat(300) { iteration ->
            val collector = OfflineMarketCollector(UnlatchedWriter())
            val go = CountDownLatch(1)
            val results = java.util.Collections.synchronizedList(mutableListOf<CollectorStart>())
            val starters = (0 until 6).map { n -> thread { go.await(); results += collector.start(request("S$n"), stamp(0)) } }
            go.countDown()
            starters.forEach { it.finish() }
            assertEquals(1, results.count { it is CollectorStart.Started }, "iteration $iteration $results")
            assertEquals(5, results.count { it == CollectorStart.Rejected(CollectorStartRejection.ACTIVE_SESSION) })
            assertEquals(1, collector.sessions.size)
        }
    }

    @Test fun `a call back into the collector while it asks the writer admits nothing`() {
        lateinit var collector: OfflineMarketCollector
        var during: CollectorStart? = null
        var calledBack = false
        val delegate = UnlatchedWriter()
        collector = OfflineMarketCollector(object : ValidatedEvidenceWriter by delegate {
            override fun sessionAvailability(session: IngestSessionId): SessionAvailability {
                // Once only: a collector that admits the nested start must fail the assertion, not recurse without end.
                if (!calledBack) { calledBack = true; during = collector.start(request("INNER"), stamp(1)) }
                return SessionAvailability.UNUSED
            }
        })
        assertTrue(collector.start(request("OUTER"), stamp(0)) is CollectorStart.Started)
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.ACTIVE_SESSION), during)
        assertEquals(listOf("OUTER"), collector.sessions.map { it.request.sessionId.value })
    }

    /**
     * Several threads drive each of several collectors over one writer that never blocks itself: after a collector's own
     * write ends unknown, that collector asks for no other write and admits no other session.
     */
    @Test fun `randomized concurrent calls never pass a collector barrier over a writer that does not block`() {
        var unknown = 0; var writes = 0; var started = 0; var refusedAfter = 0; var violations = 0
        for (seed in 0 until 150) {
            val latched = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
            val breaches = AtomicInteger()
            val asked = AtomicInteger()
            val outcomes = java.util.Random(1_000L + seed)
            val writer = object : ValidatedEvidenceWriter {
                override val config = iexConfig
                override fun sessionAvailability(session: IngestSessionId) = SessionAvailability.UNUSED
                override fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp) =
                    FrameInspection(listOf(InspectedElement.Market("SPY", RawMarketEventType.BAR, stamp(0))))
                override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
                    receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult {
                    val owner = session.value.substringBefore('-')
                    if (latched.containsKey(owner)) breaches.incrementAndGet()
                    asked.incrementAndGet()
                    Thread.yield()
                    if (synchronized(outcomes) { outcomes.nextInt(25) } == 0) {
                        latched[owner] = true
                        return EvidenceWriteResult.Unconfirmed
                    }
                    return EvidenceWriteResult.Committed(listOf(AcknowledgedReceipt(IngestPosition(session, firstSequence),
                        "SPY", RawMarketEventType.BAR, stamp(0), availableAt, AcknowledgedKind.DUPLICATE_BAR)))
                }
            }
            val collectors = (0 until 3).map { OfflineMarketCollector(writer) }
            val ids = AtomicInteger()
            val go = CountDownLatch(1)
            val admittedLate = AtomicInteger()
            val refused = AtomicInteger()
            val admitted = AtomicInteger()
            val threads = collectors.indices.flatMap { index -> (0 until 3).map { actor -> thread {
                val random = java.util.Random(seed * 97L + index * 13 + actor)
                val collector = collectors[index]
                go.await()
                // Calls no longer wait for a write in flight, so an actor needs more of them to meet as many writes.
                repeat(240) {
                    val session = collector.sessions.lastOrNull()
                    when (random.nextInt(12)) {
                        0, 1 -> {
                            val barred = latched.containsKey("C$index")
                            when (collector.start(request("C$index-${ids.incrementAndGet()}"), stamp(0))) {
                                is CollectorStart.Started -> { admitted.incrementAndGet(); if (barred) admittedLate.incrementAndGet() }
                                is CollectorStart.Rejected -> if (barred) refused.incrementAndGet()
                            }
                        }
                        2 -> session?.activate(stamp(0))
                        3, 4, 5 -> session?.offer(input("x", 60))
                        6, 7, 8 -> session?.processNext()
                        9 -> session?.stop(stamp(70))
                        10 -> if (random.nextInt(4) == 0) session?.interrupt(stamp(70))
                        else -> session?.recover(stamp(70))
                    }
                }
            } } }
            go.countDown()
            threads.forEach { it.finish() }
            unknown += latched.size; writes += asked.get(); started += admitted.get(); refusedAfter += refused.get()
            violations += breaches.get() + admittedLate.get()
            for ((index, collector) in collectors.withIndex()) {
                assertEquals(latched.containsKey("C$index"), collector.reconciliationBarrier != null, "seed=$seed C$index")
                assertTrue(collector.sessions.count { !it.state.terminal } <= 1, "seed=$seed C$index")
                collector.sessions.forEach { it.assertBalanced() }
            }
        }
        println("N9_COLLECTOR_CONCURRENT seeds=150 writes=$writes sessions=$started latchedCollectors=$unknown " +
            "refusedStartsAfterBarrier=$refusedAfter violations=$violations")
        assertTrue(unknown > 100 && writes > 1_000 && refusedAfter > 100, "$unknown $writes $refusedAfter")
        assertEquals(0, violations)
    }

    /** The real host connection; the chosen write commits and its acknowledgement is lost. */
    private class LosingConnection(val inner: JdbcMarketConnection, private val lose: Int) : MarketSqlConnection by inner {
        private var inserted = false
        private var writes = 0
        var atLoss: Map<String, List<Map<String, String?>>>? = null
        fun contents() = MarketDatasetSchema.tables.keys.associateWith { inner.query("SELECT * FROM $it ORDER BY rowid") }
        override fun execute(sql: String, arguments: List<String?>) {
            inner.execute(sql, arguments)
            if (sql.startsWith("INSERT INTO raw_receipts")) inserted = true
        }
        override fun <T> transaction(block: () -> T): T {
            inserted = false
            val result = inner.transaction(block)
            if (inserted && ++writes == lose) {
                atLoss = contents()
                throw IllegalStateException("injected: committed, acknowledgement lost")
            }
            return result
        }
    }

    @Test fun `concurrent collectors over the real writer change nothing after an unknown outcome`() {
        var runs = 0; var lost = 0; var committed = 0; var blocked = 0
        for (seed in 0 until 100) {
            val sql = LosingConnection(JdbcMarketConnection(temp.resolve("shared-$seed.db")), 1 + seed % 17)
            val store = MarketDatasetStore.open(sql, DatasetId("3a6-r3-concurrency")).also { stores += it }
            val writer = StoreBackedEvidenceWriter(store, iexConfig)
            val collectors = (0 until 4).map { OfflineMarketCollector(writer) }
            val clock = java.util.concurrent.atomic.AtomicLong(100)
            val commits = AtomicInteger()
            val refusals = AtomicInteger()
            val unknown = AtomicInteger()
            val go = CountDownLatch(1)
            val threads = collectors.indices.map { index -> thread {
                go.await()
                var session: OfflineCollectorSession? = null
                for (step in 0 until 12) {
                    if (session == null || session.state.terminal) {
                        val next = collectors[index].start(request("C$index-$step"), stamp(0))
                        session = (next as? CollectorStart.Started)?.session?.also { it.activate(stamp(0)) } ?: break
                    }
                    val at = clock.addAndGet(60)
                    session.offer(input(minuteBar(index * 100L + step), at))
                    val result = session.processNext() ?: continue
                    when {
                        result.disposition == CollectorFrameDisposition.COMMITTED -> commits.incrementAndGet()
                        result.disposition == CollectorFrameDisposition.UNCONFIRMED -> unknown.incrementAndGet()
                        result.reason == com.vela.android.lab.core.marketdataset.quality.QualityReason.RECONCILIATION_PENDING ->
                            refusals.incrementAndGet()
                    }
                }
            } }
            go.countDown()
            threads.forEach { it.finish() }
            val frozen = sql.atLoss
            if (frozen != null) {
                runs++
                assertEquals(1, unknown.get(), "seed=$seed")
                assertEquals(frozen, sql.contents(), "seed=$seed: storage changed after the unknown outcome")
                for (collector in collectors) {
                    // A collector that has not met the block yet still holds its session; ending it writes nothing.
                    collector.sessions.lastOrNull()?.takeIf { !it.state.terminal }?.stop(stamp(0))
                    assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
                        collector.start(request("LATE"), stamp(0)), "seed=$seed")
                }
                assertEquals(frozen, sql.contents(), "seed=$seed: stopping or starting changed storage")
            }
            lost += unknown.get(); committed += commits.get(); blocked += refusals.get()
        }
        println("N9_REAL_WRITER_CONCURRENT seeds=100 runsWithUnknown=$runs unknown=$lost commits=$committed " +
            "refusedPending=$blocked")
        assertTrue(runs > 80 && committed > 200 && blocked > 50, "$runs $committed $blocked")
    }

    @Test fun `N9 reproduction a stop is not completed while the last write is in flight`() {
        val writer = UnlatchedWriter()
        val collector = OfflineMarketCollector(writer)
        val first = collector.active(request("S1"))
        var during: CollectorTransition? = null
        writer.beforeReturn = { during = first.completeStop(stamp(61)) }
        first.offer(input("x", 60))
        first.requestStop(stamp(60))
        first.processNext()
        assertEquals(CollectorTransition.REJECTED_PENDING_INPUT, during)
        assertEquals(CollectorState.FAILED, first.state)
    }
}
