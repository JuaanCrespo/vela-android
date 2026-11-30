package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.readiness.*
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.7: the bounded durable collection path. Every frame is a synthetic test fixture, not market evidence. Every wait
 * is bounded, so a deadlock fails.
 */
class DurableCollectorTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun request(id: String) = CollectorSessionRequest(IngestSessionId(id), iexConfig.source, iexConfig.assetClass,
        listOf("SPY"))

    private fun limits(queue: Int = 16, batch: Int = queue, events: Int = 4_000, rotateEvents: Int = events - queue,
        receipts: Int = 8_000, rotateReceipts: Long = receipts.toLong()) = DurableCollectorLimits(
        CollectorLimits(maxQueuedFrames = queue, maxQueuedChars = 262_144, maxRecordedEvents = events,
            maxAcceptedReceipts = receipts, batched = true), batch, rotateEvents, rotateReceipts)

    private fun DurableCollector.drainAll(at: Long): List<CollectorFrameResult> {
        val results = mutableListOf<CollectorFrameResult>()
        for (call in 0 until 10_000) {
            val batch = processBatch(stamp(at))
            if (batch.frames.isEmpty() && batch.rotatedFrom == null) return results
            results += batch.frames
        }
        return fail("the queue did not drain")
    }

    @Test fun `a clean run records exact durable facts that survive a restart`() {
        val rig = rig("clean")
        val dataset = rig.create()
        val session = rig.collectMixed(dataset)
        val recorded = dataset.records()!!.single()
        assertEquals(session, recorded.session)
        assertEquals(SessionEventKind.STOPPED, recorded.ended)
        assertEquals(DurableSessionQuality.RECORDED_WITHOUT_PROBLEMS, recorded.quality)
        assertEquals(6L, recorded.committedReceipts); assertEquals(5L, recorded.lastSequence)
        assertEquals(stamp(1_200), recorded.lastReceivedAt)
        assertEquals(listOf("SPY"), recorded.scope!!.symbols)
        assertEquals(1, recorded.scope!!.admissionPolicyVersion)
        assertEquals(5, recorded.scope!!.qualityPolicyVersion)
        val diagnostics = recorded.diagnostics!!
        assertTrue(recorded.diagnosticsFinal)
        assertEquals(6L, diagnostics.offered); assertEquals(6L, diagnostics.committedFrames)
        assertTrue(DurableLimitation.COVERAGE_NOT_DURABLE in recorded.limitations)
        assertTrue(DurableLimitation.NO_TRADING_OR_TRAINING_AUTHORIZATION in recorded.limitations)
        rig.processDeath()
        assertEquals(listOf(recorded), rig.open().records())
    }

    @Test fun `offering and reading readiness never wait for a write in progress`() {
        val rig = rig("nonblocking")
        val dataset = rig.create()
        val collector = rig.collector(dataset, limits(queue = 64))
        collector.begin("S1")
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        dataset.probe = {
            if (it == CrashPoint.DURING_TRANSACTION) { dataset.probe = null; inside.countDown(); release.await(30, TimeUnit.SECONDS) }
        }
        collector.deliver(rig, candle(17), 1_100)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val consumer = pool.submit<DurableBatch> { collector.processBatch(stamp(1_100)) }
            assertTrue(inside.await(20, TimeUnit.SECONDS))
            val producer = pool.submit<List<CollectorOfferStatus>> {
                (0 until 20).map { collector.deliver(rig, candle(18L + it), 1_200L + it * 60).status }
            }
            assertEquals(List(20) { CollectorOfferStatus.QUEUED }, producer.get(10, TimeUnit.SECONDS),
                "the transport side waited for storage")
            val readiness = pool.submit<CollectionReadinessSnapshot> {
                collector.readiness(runtimeApproved = true, simulated = true)
            }.get(10, TimeUnit.SECONDS)
            assertEquals(CollectionPhase.ACTIVE, readiness.phase, "a write in progress is not an unresolved one")
            assertTrue(dataset.status().writing)
            assertNotNull(dataset.status().pendingOperation)
            assertFalse(consumer.isDone, "the write is still open")
            release.countDown()
            consumer.get(20, TimeUnit.SECONDS)
        } finally { release.countDown(); pool.shutdownNow() }
        assertEquals(20, collector.drainAll(3_000).size)
        assertTrue(collector.stop(stamp(3_000)).recorded)
        assertEquals(21L, rig.count("raw_receipts"))
    }

    /** N15 on the durable path: the injected clock is the only outside code it calls while a call is in progress. */
    @Test fun `a clock that calls back from another thread during a call blocks nothing`() {
        val rig = rig("callback")
        val dataset = rig.create()
        var inside: (() -> Unit)? = null
        var everyCall: (() -> Unit)? = null
        val consumer = Thread.currentThread()
        val source = TrustedTimeSource {
            if (Thread.currentThread() === consumer) {
                inside?.also { inside = null }?.invoke()
                everyCall?.invoke()
            }
            rig.clock.source.latestSample()
        }
        val collector = DurableCollector(dataset, iexConfig, TimeAdmission(testPolicy, source, rig.clock.monotonic))
        val answers = java.util.concurrent.ConcurrentHashMap<String, Any>()
        var called = 0
        fun fromAnotherThread() {
            answers.clear()
            val calls = thread(isDaemon = true) {
                answers["readiness"] = collector.readiness()
                answers["status"] = dataset.status()
                answers["verify"] = dataset.verify()
                answers["records"] = dataset.records() ?: "none"
                answers["start"] = collector.start(request("S9"), stamp(1_100))
                answers["processBatch"] = collector.processBatch(stamp(1_100))
                answers["recover"] = collector.recover(stamp(1_100))
                answers["connectionLost"] = collector.connectionLost(stamp(1_100)) ?: "nothing collecting"
                answers["offer"] = collector.offer(input(candle(19), 1_100)) ?: "nothing collecting"
                answers["stop"] = collector.stop(stamp(1_100))
            }
            calls.join(20_000)
            assertFalse(calls.isAlive, "a call waited; answered ${answers.keys}")
            assertEquals(10, answers.size, "${answers.keys}")
            called++
        }
        // During the start: nothing is collecting yet and every other call answers at once. The stop among them is
        // carried out by the start itself (3.a.7-R1, B8), so nothing is started and nothing is recorded.
        rig.clock.now.set(1_000)
        inside = ::fromAnotherThread
        assertEquals(DurableStart.Refused(DurableStartRefusal.TERMINATED_WHILE_STARTING),
            collector.start(request("S1"), stamp(1_000)))
        assertEquals(DurableStart.Refused(DurableStartRefusal.BUSY), answers["start"])
        assertTrue((answers["processBatch"] as DurableBatch).busy)
        assertTrue(answers["recover"] is RecoveryOutcome.Refused)
        assertEquals("nothing collecting", answers["offer"])
        assertTrue((answers["stop"] as DurableStop).busy)
        assertEquals(0L, rig.count("ingest_sessions"))
        assertEquals(DurableStart.Started(IngestSessionId("S1")), collector.start(request("S1"), stamp(1_000)))
        // During a write.
        collector.deliver(rig, candle(17), 1_100)
        inside = ::fromAnotherThread
        val batch = collector.processBatch(stamp(1_100))
        assertEquals(2, called)
        assertFalse(batch.busy)
        assertTrue(batch.frames.isNotEmpty() &&
            batch.frames.all { it.disposition == CollectorFrameDisposition.COMMITTED }, "$batch")
        assertEquals(DurableStart.Refused(DurableStartRefusal.BUSY), answers["start"])
        assertTrue((answers["processBatch"] as DurableBatch).busy)
        assertEquals(CollectorTransition.APPLIED, answers["connectionLost"])
        assertEquals(CollectorOfferStatus.QUEUED, (answers["offer"] as CollectorOffer).status)
        val asked = answers["stop"] as DurableStop
        assertTrue(asked.busy); assertFalse(asked.recorded); assertEquals(CollectorState.STOPPING, asked.state)
        // The stop asked meanwhile was carried out by that call (3.a.7-R1, B8): what was queued is written, the end is
        // recorded and nothing is collecting. Asking again only answers what happened.
        assertTrue(batch.ended && batch.recorded, "$batch")
        assertNull(collector.offer(input(candle(20), 1_100)))
        val stopped = collector.stop(stamp(1_100))
        assertTrue(stopped.recorded); assertFalse(stopped.busy)
        assertEquals(CollectorState.STOPPED, stopped.state)
        assertEquals(2L, rig.count("raw_receipts"))
        val kinds = rig.rows("session_events", "ORDER BY event_number").map { it["kind"] }
        assertEquals(listOf("STARTED", "ACTIVATED", "CONNECTION_LOST", "STOPPED"), kinds.filter { it != "CHECKPOINT" })
        // At every clock call of a write, the dataset's own reads answer too: none is made while it is held.
        collector.begin("S2", 1_100)
        collector.deliver(rig, candle(18), 1_100)
        var clockCalls = 0
        everyCall = {
            val other = thread(isDaemon = true) { dataset.records(); dataset.verify() }
            other.join(20_000)
            assertFalse(other.isAlive, "the clock was asked while the dataset was held, call $clockCalls")
            clockCalls++
        }
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.processBatch(stamp(1_100)).frames.single().disposition)
        everyCall = null
        assertTrue(clockCalls >= 2, "the session and the writer both ask: $clockCalls")
        println("V2_CLOCK_CALLBACK phases=$called calls=${answers.size} writeClockCalls=$clockCalls waited=0")
    }

    @Test fun `saturation refuses explicitly, counts every refusal and records it`() {
        val rig = rig("saturation")
        val dataset = rig.create()
        val collector = rig.collector(dataset, limits(queue = 4))
        collector.begin("S1")
        val offers = (0 until 10).map { collector.deliver(rig, candle(17L + it), 1_100L + it * 60).status }
        assertEquals(List(4) { CollectorOfferStatus.QUEUED } + List(6) { CollectorOfferStatus.OVERFLOW }, offers)
        val batch = collector.processBatch(stamp(2_000))
        assertEquals(4, batch.frames.count { it.disposition == CollectorFrameDisposition.COMMITTED })
        assertTrue(batch.recorded)
        assertEquals(4L, rig.count("raw_receipts"))
        rig.processDeath()
        val owner = rig.open()
        owner.recoverInterruptedSessions(stamp(2_100))
        val record = owner.records()!!.single()
        val diagnostics = record.diagnostics!!
        assertEquals(10L, diagnostics.offered); assertEquals(4L, diagnostics.committedFrames)
        assertEquals(6L, diagnostics.overflowFrames); assertEquals(6L, diagnostics.reasons[QualityReason.QUEUE_OVERFLOW])
        assertFalse(record.diagnosticsFinal, "recorded at a checkpoint, not at an end")
        assertTrue(DurableLimitation.DIAGNOSTICS_UNAVAILABLE_AFTER_LAST_CHECKPOINT in record.limitations)
        assertEquals(DurableSessionQuality.REVIEW_REQUIRED, record.quality)
    }

    @Test fun `a slow writer under a burst loses nothing silently`() {
        val rig = rig("slow")
        val dataset = rig.create()
        val collector = rig.collector(dataset, limits(queue = 8))
        collector.begin("S1")
        dataset.probe = { if (it == CrashPoint.DURING_TRANSACTION) Thread.sleep(5) }
        val frames = 400
        val queued = java.util.concurrent.atomic.AtomicInteger()
        val refused = java.util.concurrent.atomic.AtomicInteger()
        val committed = java.util.concurrent.atomic.AtomicInteger()
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        val at = 2_000L
        rig.clock.now.set(at)
        val producer = thread {
            repeat(frames) { index ->
                // Quotes of one instant: availability never regresses, whatever is refused.
                val status = collector.offer(input(quote(bid = "1.${index + 1}", time = minuteText(30)), at))!!.status
                if (status == CollectorOfferStatus.QUEUED) queued.incrementAndGet() else refused.incrementAndGet()
                if (index % 25 == 0) Thread.sleep(1)
            }
            finished.set(true)
        }
        val deadline = System.nanoTime() + 60 * SECOND
        while (System.nanoTime() < deadline) {
            val done = finished.get()
            val batch = collector.processBatch(stamp(at))
            committed.addAndGet(batch.frames.count { it.disposition == CollectorFrameDisposition.COMMITTED })
            if (done && batch.frames.isEmpty()) break
        }
        producer.join(20_000); assertFalse(producer.isAlive)
        assertTrue(collector.stop(stamp(at)).recorded)
        assertEquals(frames, queued.get() + refused.get())
        assertEquals(queued.get(), committed.get(), "every queued frame was decided")
        assertEquals(committed.get().toLong(), rig.count("raw_receipts"))
        val diagnostics = dataset.records()!!.single().diagnostics!!
        assertEquals(frames.toLong(), diagnostics.offered)
        assertEquals(refused.get().toLong(), diagnostics.overflowFrames)
        println("V2_BURST frames=$frames committed=${committed.get()} refused=${refused.get()}")
    }

    @Test fun `queued frames are committed together in one operation`() {
        val rig = rig("batch")
        val dataset = rig.create()
        val collector = rig.collector(dataset, limits(queue = 64))
        collector.begin("S1")
        repeat(40) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
        val before = rig.reference().anchor.generation
        val batch = collector.processBatch(stamp(4_000))
        assertEquals(40, batch.frames.size)
        assertEquals((0L until 40L).toList(), batch.frames.map { it.firstSequence })
        assertEquals(before + 1, rig.reference().anchor.generation)
        assertEquals(40L, rig.count("canonical_revisions"))
    }

    @Test fun `a storage failure ends the session, is recorded and allows a later one`() {
        val rig = rig("failure")
        var connection: com.vela.android.lab.core.marketdataset.storage.JdbcMarketConnection? = null
        rig.storage.wrap = { connection = it as com.vela.android.lab.core.marketdataset.storage.JdbcMarketConnection; it }
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        connection!!.failAfterSql = "INSERT INTO raw_receipts"
        val result = collector.store(rig, candle(17), 1_100)
        assertEquals(QualityReason.STORAGE_FAILURE, result.reason)
        connection!!.failAfterSql = null
        assertNull(collector.currentSession)
        val record = dataset.records()!!.single()
        assertEquals(SessionEventKind.FAILED, record.ended)
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, record.quality)
        assertEquals(0L, record.committedReceipts)
        assertEquals(CollectionPhase.REVIEW_REQUIRED, collector.readiness(runtimeApproved = true, simulated = true).phase)
        collector.begin("S2", 1_200)
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.store(rig, candle(18), 1_200).disposition)
    }

    @Test fun `connection interruptions are durable facts`() {
        val rig = rig("interruption")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_110)))
        assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(stamp(1_150)))
        collector.store(rig, candle(18), 1_200)
        assertTrue(collector.stop(stamp(1_200)).recorded)
        val kinds = rig.rows("session_events", "ORDER BY event_number").map { it["kind"] }
        assertTrue("CHECKPOINT" in kinds, "$kinds")
        assertEquals(listOf("STARTED", "ACTIVATED", "CONNECTION_LOST", "CONNECTION_RECOVERED", "STOPPED"),
            kinds.filter { it != "CHECKPOINT" })
        val record = dataset.records()!!.single()
        assertEquals(1L, record.diagnostics!!.connectionInterruptions)
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, record.quality)
    }

    @Test fun `an explicit stop writes the queued input and an interruption discards it`() {
        for (interrupt in listOf(false, true)) {
            val rig = rig("end-$interrupt")
            val dataset = rig.create()
            val collector = rig.collector(dataset)
            collector.begin("S1")
            repeat(3) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
            val stop = if (interrupt) collector.interrupt(stamp(1_300)) else collector.stop(stamp(1_300))
            assertTrue(stop.recorded)
            assertEquals(if (interrupt) CollectorState.FAILED else CollectorState.STOPPED, stop.state)
            assertEquals(if (interrupt) 0L else 3L, rig.count("raw_receipts"))
            val diagnostics = dataset.records()!!.single().diagnostics!!
            assertEquals(if (interrupt) 3L else 0L, diagnostics.discardedFrames)
            assertNull(collector.offer(input(candle(30), 1_900)))
            assertEquals(if (interrupt) CollectionPhase.REVIEW_REQUIRED else CollectionPhase.STOPPED,
                collector.readiness(runtimeApproved = true, simulated = true).phase)
        }
    }

    @Test fun `an unknown outcome stops everything until reconciled and recovered`() {
        val rig = rig("unknown")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        repeat(3) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
        dataset.probe = { if (it == CrashPoint.AFTER_COMMIT) throw IllegalStateException("injected") }
        val batch = collector.processBatch(stamp(1_300))
        assertTrue(batch.ended); assertFalse(batch.recorded)
        assertEquals(List(3) { CollectorFrameDisposition.UNCONFIRMED }, batch.frames.map { it.disposition })
        val readiness = collector.readiness(runtimeApproved = true, simulated = true)
        assertEquals(CollectionPhase.REVIEW_REQUIRED, readiness.phase)
        assertTrue(ReadinessBlocker.UNKNOWN_PERSISTENCE in readiness.blockers)
        assertNull(readiness.storedReceipts)
        assertFalse(readiness.canStart)
        dataset.probe = null
        rig.processDeath()
        val owner = rig.open()
        val report = owner.reconcile()
        assertEquals(ReconciliationOutcome.CONFIRMED_COMMITTED, report.outcome)
        assertEquals(3, report.receiptCount)
        owner.resolve(report)
        val recovering = rig.collector(owner)
        assertEquals(CollectionPhase.REVIEW_REQUIRED, recovering.readiness(true, true).phase)
        assertTrue(recovering.recover(stamp(1_400)) is RecoveryOutcome.Recovered)
        val after = recovering.readiness(runtimeApproved = true, simulated = true)
        assertEquals(CollectionPhase.NOT_STARTED, after.phase)
        assertEquals(RecoveryReadiness.VERIFIED, after.recovery)
        assertEquals(3L, after.storedReceipts)
        assertTrue(after.canStart)
        val record = owner.records()!!.single()
        assertNull(record.diagnostics, "nothing about the interrupted batch was ever recorded")
        assertEquals(DurableSessionQuality.REVIEW_REQUIRED, record.quality)
        assertEquals(3L, record.committedReceipts)
    }

    @Test fun `a long collection continues in new sessions without losing or reordering anything`() {
        val rig = rig("rotation")
        val dataset = rig.create()
        val collector = rig.collector(dataset, limits(queue = 8, batch = 4, receipts = 20, rotateReceipts = 6))
        collector.begin("run")
        var at = 1_100L
        var minute = 17L
        val results = mutableListOf<CollectorFrameResult>()
        repeat(15) {
            repeat(4) { collector.deliver(rig, candle(minute++), at); at += 60 }
            results += collector.processBatch(stamp(at)).frames
        }
        results += collector.drainAll(at)
        assertEquals(60, results.count { it.disposition == CollectorFrameDisposition.COMMITTED })
        assertTrue(collector.stop(stamp(at)).recorded)
        assertEquals(60L, rig.count("raw_receipts"))
        val records = dataset.records()!!.sortedBy { it.startedAt }
        assertTrue(records.size > 4, "${records.size}")
        assertEquals(records.dropLast(1).map { SessionEventKind.ROTATED }, records.dropLast(1).map { it.ended })
        assertEquals(SessionEventKind.STOPPED, records.last().ended)
        val byId = records.associateBy { it.session.value }
        for (index in 1 until records.size) {
            val record = byId.getValue("run~$index")
            assertEquals(if (index == 1) "run" else "run~${index - 1}", record.scope!!.continuationOf!!.value)
        }
        assertEquals(60L, records.sumOf { it.committedReceipts })
        // The last segment may have been opened just before the stop and hold nothing; that is recorded as no data.
        assertTrue(records.dropLast(1).all { it.quality == DurableSessionQuality.RECORDED_WITHOUT_PROBLEMS } &&
            records.last().quality == (if (records.last().committedReceipts == 0L) DurableSessionQuality.NO_DATA
                else DurableSessionQuality.RECORDED_WITHOUT_PROBLEMS), records.map { it.quality }.toString())
        val history = rig.repository().capture(durableRequest()).value()
        assertEquals((17L until 77L).toList(), history.bars.map { it.identity.startTime.epochSecond / 60 })
        // Stored order: every session's receipts are later than the session before it.
        val ordered = rig.rows("raw_receipts", "ORDER BY available_sec").map { it["session_id"] }
        assertEquals(ordered, ordered.sortedBy { id -> records.indexOfFirst { it.session.value == id } })
        println("V2_ROTATION sessions=${records.size} receipts=60 lost=0")
    }

    @Test fun `rotation under concurrent offers accounts for every delivery`() {
        val rig = rig("concurrent-rotation")
        val dataset = rig.create()
        val collector = rig.collector(dataset, limits(queue = 16, batch = 5, receipts = 64, rotateReceipts = 20))
        collector.begin("run")
        val at = 2_000L
        rig.clock.now.set(at)
        val frames = 600
        val queued = java.util.concurrent.atomic.AtomicInteger()
        val refused = java.util.concurrent.atomic.AtomicInteger()
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        val producer = thread {
            repeat(frames) { index ->
                val offer = collector.offer(input(quote(bid = "1.${index + 1}", time = minuteText(30)), at))
                if (offer?.status == CollectorOfferStatus.QUEUED) queued.incrementAndGet() else refused.incrementAndGet()
                if (index % 4 == 0) Thread.sleep(8)
            }
            finished.set(true)
        }
        var rotations = 0
        val deadline = System.nanoTime() + 60 * SECOND
        while (System.nanoTime() < deadline) {
            val done = finished.get()
            val batch = collector.processBatch(stamp(at))
            if (batch.rotatedFrom != null) rotations++
            assertFalse(batch.ended, "$batch")
            if (done && batch.frames.isEmpty() && batch.rotatedFrom == null) break
        }
        producer.join(20_000); assertFalse(producer.isAlive)
        assertTrue(collector.stop(stamp(at)).recorded)
        val records = dataset.records()!!
        val stored = rig.count("raw_receipts")
        assertEquals(queued.get().toLong(), stored, "every queued delivery was stored exactly once")
        assertEquals(frames, queued.get() + refused.get())
        assertEquals(stored, records.sumOf { it.committedReceipts })
        assertEquals(frames.toLong(), records.sumOf { it.diagnostics!!.offered })
        assertEquals(refused.get().toLong(), records.sumOf { it.diagnostics!!.overflowFrames + it.diagnostics!!.outsideCollectionFrames })
        assertTrue(rotations >= 2, "$rotations stored=$stored")
        println("V2_CONCURRENT_ROTATION frames=$frames stored=$stored refused=${refused.get()} rotations=$rotations")
    }

    @Test fun `history beyond the offline writer's memory stays usable and a full minute is refused explicitly`() {
        val rig = rig("beyond")
        val dataset = rig.create()
        val collector = rig.collector(dataset, DurableCollectorLimits())
        collector.begin("S1")
        // More bar receipts than the offline writer can remember (4096).
        var minute = 17L
        var at = 1_100L
        repeat(18) {
            repeat(250) { collector.deliver(rig, candle(minute++), at); at += 60 }
            val batch = collector.processBatch(stamp(at))
            assertEquals(250, batch.frames.count { it.disposition == CollectorFrameDisposition.COMMITTED })
        }
        assertTrue(rig.count("raw_receipts") > 4_096)
        // A correction of the very first minute is judged against its stored history.
        val corrected = collector.store(rig, candle(17, "3", "u"), at)
        assertEquals(CollectorFrameDisposition.COMMITTED, corrected.disposition, "$corrected")
        assertEquals(2L, rig.rows("canonical_revisions", "WHERE start_sec=${17 * 60}").size.toLong())
        // 510 more receipts of one minute fill it to the canonical bound of 512; the next is refused, not truncated.
        var duplicates = 0
        while (duplicates < 510) {
            val count = minOf(250, 510 - duplicates)
            repeat(count) { collector.deliver(rig, candle(17, "3", "u"), at) }
            assertEquals(count, collector.processBatch(stamp(at)).frames.count { it.disposition == CollectorFrameDisposition.COMMITTED })
            duplicates += count
        }
        assertEquals(512L, rig.rows("raw_receipts", "WHERE event_sec=${17 * 60}").size.toLong())
        val full = collector.store(rig, candle(17, "3", "u"), at)
        assertEquals(QualityReason.BAR_HISTORY_CAPACITY, full.reason)
        assertEquals(512L, rig.rows("raw_receipts", "WHERE event_sec=${17 * 60}").size.toLong())
    }

    @Test fun `committed availability orders the whole dataset, across sessions and owners`() {
        val rig = rig("order")
        val dataset = rig.create()
        rig.collectMixed(dataset)
        rig.processDeath()
        val owner = rig.open()
        val collector = rig.collector(owner)
        collector.begin("S2", 1_300)
        // Declared before availability another session committed.
        val earlier = collector.store(rig, candle(19), 1_150)
        assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION, earlier.reason)
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.store(rig, candle(19), 1_200).disposition)
    }

    @Test fun `without usable trusted time nothing starts and unadmitted times store nothing`() {
        val rig = rig("clock")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        rig.clock.available = false
        assertEquals(DurableStart.Refused(DurableStartRefusal.CLOCK_UNAVAILABLE), collector.start(request("S1"), stamp(1_000)))
        assertEquals(0L, rig.count("ingest_sessions"))
        rig.clock.available = true
        collector.begin("S1")
        rig.clock.now.set(1_100)
        // Far in the future: refused as it arrives, and it poisons nothing.
        val future = collector.offer(input(candle(17), 4_000_000_000L))!!
        assertEquals(CollectorOfferStatus.CLOCK_NOT_ADMITTED, future.status)
        val event = collector.offer(input(candle(1_000_000), 1_100))!!
        assertEquals(CollectorOfferStatus.QUEUED, event.status)
        assertEquals(QualityReason.EVENT_TIME_NOT_ADMITTED, collector.processBatch(stamp(1_100)).frames.single().reason)
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.store(rig, candle(17), 1_100).disposition)
        rig.clock.available = false
        assertEquals(CollectorOfferStatus.CLOCK_NOT_ADMITTED, collector.offer(input(candle(18), 1_200))!!.status)
        rig.clock.available = true
        assertTrue(collector.stop(stamp(1_200)).recorded)
        assertEquals(1L, rig.count("raw_receipts"))
        val diagnostics = dataset.records()!!.single().diagnostics!!
        assertEquals(1L, diagnostics.reasons[QualityReason.RECEIPT_TIME_NOT_ADMITTED])
        assertEquals(1L, diagnostics.reasons[QualityReason.EVENT_TIME_NOT_ADMITTED])
        assertEquals(1L, diagnostics.reasons[QualityReason.TRUSTED_TIME_UNAVAILABLE])
        assertNull(diagnostics.reasons[QualityReason.CLOCK_REGRESSION], "a refused future receipt marked later ones")
    }

    @Test fun `the writer itself refuses times trusted time does not admit`() {
        val rig = rig("writer-clock")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        val writer = DurableEvidenceWriter(dataset, iexConfig, rig.admission)
        rig.clock.now.set(1_100)
        fun write(text: String, at: Long) = writer.write(IngestSessionId("S1"), IngestSequence(0), 0, text, stamp(at), stamp(at))
        assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.CLOCK_NOT_ADMITTED), write(candle(17), 2_000))
        assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.CLOCK_NOT_ADMITTED), write(candle(500), 1_100))
        assertEquals(0L, rig.count("raw_receipts"))
        assertTrue(write(candle(17), 1_100) is EvidenceWriteResult.Committed)
    }
}
