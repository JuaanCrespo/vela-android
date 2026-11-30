package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.minuteText
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.readiness.*
import com.vela.android.lab.ui.dashboard.VelaCollectionReadinessContent
import com.vela.android.lab.ui.dashboard.VelaCollectionReadinessPresentation
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * 3.a.7-R1: stop and interrupt against every other part of a run, from the same thread and another. Interleavings are
 * placed with the commit protocol's test points, the injected clock and the writer; the randomized cases check the
 * accounting of every delivery. Every frame is a synthetic fixture and every wait is bounded.
 */
internal class CollectorLifecycleMatrixTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun request(id: String) = CollectorSessionRequest(IngestSessionId(id), iexConfig.source, iexConfig.assetClass,
        listOf("SPY"))

    private fun DurableCollector.ask(call: String, at: Long) =
        if (call == "stop") stop(stamp(at)) else interrupt(stamp(at))

    /** From the calling thread, or from another that must return without waiting for the one it interrupts. */
    private fun DurableCollector.askFrom(onThread: String, call: String, at: Long): DurableStop {
        if (onThread == "same") return ask(call, at)
        var answer: DurableStop? = null
        val other = thread(isDaemon = true) { answer = ask(call, at) }
        other.join(20_000)
        assertFalse(other.isAlive, "the request waited")
        return answer!!
    }

    private fun DurableRig.sessions() = rows("ingest_sessions", "ORDER BY session_id").map { it["session_id"] }

    private fun ending(call: String) = if (call == "stop") SessionEventKind.STOPPED else SessionEventKind.FAILED

    /** Every delivery that got an answer from a session is in exactly one durable count, and none is pending. */
    private fun assertAccounted(records: List<DurableSessionRecord>, offered: Long) {
        assertTrue(records.all { it.diagnosticsFinal }, "$records")
        for (record in records) {
            val d = record.diagnostics!!
            assertEquals(d.offered, d.committedFrames + d.controlFrames + d.rejectedFrames + d.overflowFrames +
                d.discardedFrames + d.outsideCollectionFrames + d.reconciliationFrames + d.unconfirmedFrames +
                d.abortedFrames + d.pendingFrames, "${record.session} $d")
            assertEquals(0L, d.pendingFrames)
        }
        assertEquals(offered, records.sumOf { it.diagnostics!!.offered })
    }

    @ParameterizedTest
    @CsvSource("stop,same", "interrupt,same", "stop,other", "interrupt,other")
    fun `during the clock question of a start nothing is recorded`(call: String, onThread: String) {
        val rig = rig("clock-start-$call-$onThread")
        val dataset = rig.create()
        var inside: (() -> Unit)? = null
        val source = TrustedTimeSource { inside?.also { inside = null }?.invoke(); rig.clock.source.latestSample() }
        val collector = DurableCollector(dataset, iexConfig, TimeAdmission(testPolicy, source, rig.clock.monotonic))
        var asked: DurableStop? = null
        var during: CollectorPhase? = null
        inside = { asked = collector.askFrom(onThread, call, 1_000); during = collector.phase }
        rig.clock.now.set(1_000)
        assertEquals(DurableStart.Refused(DurableStartRefusal.TERMINATED_WHILE_STARTING),
            collector.start(request("S1"), stamp(1_000)))
        assertTrue(asked!!.busy)
        assertEquals(CollectorState.STARTING, asked!!.state)
        assertEquals(CollectorPhase.STOP_REQUESTED, during)
        assertEquals(CollectorPhase.IDLE, collector.phase)
        assertEquals(emptyList<String?>(), rig.sessions())
        assertEquals(0L, rig.reference().anchor.generation)
    }

    @ParameterizedTest
    @CsvSource("stop,same", "interrupt,same", "stop,other", "interrupt,other")
    fun `during the clock question of a write the batch follows the request`(call: String, onThread: String) {
        val rig = rig("clock-write-$call-$onThread")
        val dataset = rig.create()
        var inside: (() -> Unit)? = null
        val source = TrustedTimeSource { inside?.also { inside = null }?.invoke(); rig.clock.source.latestSample() }
        val collector = DurableCollector(dataset, iexConfig, TimeAdmission(testPolicy, source, rig.clock.monotonic))
        collector.begin("S1")
        repeat(2) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
        var asked: DurableStop? = null
        inside = { asked = collector.askFrom(onThread, call, 1_200) }
        val batch = collector.processBatch(stamp(1_200))
        assertTrue(asked!!.busy)
        assertTrue(batch.ended && batch.recorded, "$batch")
        assertEquals(if (call == "stop") 2L else 0L, rig.count("raw_receipts"))
        val record = dataset.records()!!.single()
        assertEquals(ending(call), record.ended)
        assertAccounted(listOf(record), 2)
        assertEquals(if (call == "stop") CollectorPhase.STOPPED else CollectorPhase.FAILED, collector.phase)
    }

    @ParameterizedTest
    @CsvSource("stop,same", "interrupt,same", "stop,other", "interrupt,other")
    fun `during the inspection of a frame the rest of the queue follows the request`(call: String, onThread: String) {
        val rig = rig("inspect-$call-$onThread")
        val dataset = rig.create()
        val real = DurableEvidenceWriter(dataset, iexConfig, rig.admission)
        var collector: DurableCollector? = null
        var asked: DurableStop? = null
        collector = DurableCollector(dataset, iexConfig, rig.admission, DurableCollectorLimits(),
            object : BatchEvidenceWriter by real {
                override fun inspect(text: String, receivedAt: MarketTimestamp,
                    availableAt: MarketTimestamp): FrameInspection {
                    if (asked == null) asked = collector!!.askFrom(onThread, call, 1_300)
                    return real.inspect(text, receivedAt, availableAt)
                }
            })
        collector.begin("S1")
        repeat(3) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
        val batch = collector.processBatch(stamp(1_300))
        assertTrue(batch.ended, "$batch")
        // Deliveries an interruption discards from the queue are counted, not answered one by one.
        assertEquals(if (call == "stop") 3 else 1, batch.frames.size, "$batch")
        assertEquals(if (call == "stop") 3L else 0L, rig.count("raw_receipts"))
        val record = dataset.records()!!.single()
        assertEquals(ending(call), record.ended)
        assertAccounted(listOf(record), 3)
    }

    @ParameterizedTest
    @CsvSource("stop,same", "interrupt,same", "stop,other", "interrupt,other")
    fun `a delivery being admitted while a request is made is refused`(call: String, onThread: String) {
        val rig = rig("admission-$call-$onThread")
        val dataset = rig.create()
        var inside: (() -> Unit)? = null
        val source = TrustedTimeSource { inside?.also { inside = null }?.invoke(); rig.clock.source.latestSample() }
        val collector = DurableCollector(dataset, iexConfig, TimeAdmission(testPolicy, source, rig.clock.monotonic))
        collector.begin("S1")
        rig.clock.now.set(1_100)
        var asked: DurableStop? = null
        // The clock is asked about an arriving delivery before it is routed: the request is made in between.
        inside = { asked = collector.askFrom(onThread, call, 1_100) }
        val offer = collector.offer(input(candle(17), 1_100))
        assertNotEquals(CollectorOfferStatus.QUEUED, offer?.status)
        assertFalse(asked!!.busy, "no consumer call was running, so the request ended the run")
        assertTrue(asked!!.recorded)
        assertEquals(0L, rig.count("raw_receipts"))
        assertEquals(ending(call), dataset.records()!!.single().ended)
    }

    @ParameterizedTest
    @CsvSource("BEFORE_PENDING,stop", "BEFORE_PENDING,interrupt", "AFTER_PENDING,stop", "AFTER_PENDING,interrupt",
        "DURING_TRANSACTION,stop", "DURING_TRANSACTION,interrupt", "AFTER_COMMIT,stop", "AFTER_COMMIT,interrupt",
        "BEFORE_ANCHOR,stop", "BEFORE_ANCHOR,interrupt", "AFTER_ANCHOR,stop", "AFTER_ANCHOR,interrupt")
    fun `at every point of a write only an announced one still reaches storage`(point: CrashPoint, call: String) {
        val rig = rig("write-$point-$call")
        val dataset = rig.create()
        val collector = rig.collector(dataset, DurableCollectorLimits(maxBatchFrames = 1))
        collector.begin("S1")
        repeat(3) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
        var asked: DurableStop? = null
        dataset.probe = { if (it == point && asked == null) asked = collector.askFrom("other", call, 1_300) }
        val batch = collector.processBatch(stamp(1_300))
        dataset.probe = null
        assertTrue(asked!!.busy)
        assertTrue(batch.ended && batch.recorded, "$batch")
        // The first write is in flight from the moment it passed the admission; the two behind it never started.
        val announced = point != CrashPoint.BEFORE_PENDING
        assertEquals(if (call == "stop") 3L else if (announced) 1L else 0L, rig.count("raw_receipts"))
        assertEquals(if (call == "stop") 3 else 1, batch.frames.size, "$batch")
        val record = dataset.records()!!.single()
        assertEquals(ending(call), record.ended)
        assertAccounted(listOf(record), 3)
        assertNull(rig.reference().pending)
    }

    @ParameterizedTest
    @CsvSource("BEFORE_PENDING,stop", "BEFORE_PENDING,interrupt", "AFTER_PENDING,stop", "AFTER_PENDING,interrupt",
        "BEFORE_TRANSACTION,stop", "BEFORE_TRANSACTION,interrupt", "DURING_TRANSACTION,stop",
        "DURING_TRANSACTION,interrupt", "AFTER_COMMIT,stop", "AFTER_COMMIT,interrupt", "BEFORE_ANCHOR,stop",
        "BEFORE_ANCHOR,interrupt", "AFTER_ANCHOR,stop", "AFTER_ANCHOR,interrupt")
    fun `at every point of the move to a new session the request is carried out`(point: CrashPoint, call: String) {
        val rig = rig("move-$point-$call")
        val dataset = rig.create()
        val collector = rig.collector(dataset, DurableCollectorLimits(rotateAtReceipts = 2))
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        collector.store(rig, candle(18), 1_200)
        var asked: DurableStop? = null
        var phase: CollectorPhase? = null
        // Nothing is queued, so these are the points of the operation that names the next session. One delivery arrives
        // while it is being recorded.
        dataset.probe = {
            if (it == point && asked == null) {
                assertEquals(CollectorOfferStatus.QUEUED, collector.deliver(rig, candle(19), 1_260).status)
                asked = collector.askFrom("other", call, 1_260)
                phase = collector.phase
            }
        }
        // The moment the new session starts receiving, which is after the request.
        var taken: CollectorOffer? = null
        collector.routed = { taken = collector.offer(input(candle(20), 1_260)) }
        val batch = collector.processBatch(stamp(1_260))
        dataset.probe = null
        collector.routed = null
        assertTrue(asked!!.busy)
        assertEquals(CollectorPhase.STOP_REQUESTED, phase)
        assertTrue(batch.ended && batch.recorded, "$batch")
        val announced = point != CrashPoint.BEFORE_PENDING
        assertEquals(if (announced) listOf("S1", "S1~1") else listOf("S1"), rig.sessions())
        assertEquals(if (call == "stop") 3L else 2L, rig.count("raw_receipts"))
        val records = dataset.records()!!.sortedBy { it.session.value }
        assertEquals(if (announced) listOf(SessionEventKind.ROTATED, ending(call)) else listOf(ending(call)),
            records.map { it.ended })
        assertEquals(if (announced) CollectorOfferStatus.NOT_COLLECTING else null, taken?.status)
        assertAccounted(records, if (announced) 4 else 3)
        assertEquals(emptyList<IngestSessionId>(), dataset.status().openSessions)
        assertNull(collector.currentSession)
        assertNull(collector.offer(input(candle(20), 1_300)))
        // A later run is an ordinary one: nothing of the withdrawal remains.
        collector.begin("S2", 1_300)
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.store(rig, candle(21), 1_400).disposition)
    }

    @ParameterizedTest
    @ValueSource(strings = ["stop", "interrupt"])
    fun `immediately before and after a move to a new session`(call: String) {
        for (after in listOf(false, true)) {
            val rig = rig("around-$call-$after")
            val dataset = rig.create()
            val collector = rig.collector(dataset, DurableCollectorLimits(rotateAtReceipts = 2))
            collector.begin("S1")
            collector.store(rig, candle(17), 1_100)
            collector.store(rig, candle(18), 1_200)
            if (after) assertNotNull(collector.processBatch(stamp(1_250)).rotatedFrom)
            collector.deliver(rig, candle(19), 1_260)
            val answer = collector.ask(call, 1_260)
            assertFalse(answer.busy)
            assertTrue(answer.recorded, "$answer")
            assertEquals(if (after) listOf("S1", "S1~1") else listOf("S1"), rig.sessions(), "$call after=$after")
            assertEquals(if (call == "stop") 3L else 2L, rig.count("raw_receipts"))
            assertAccounted(dataset.records()!!, 3)
        }
    }

    @Test fun `an interruption during the drain of a stop discards what was not yet announced`() {
        val rig = rig("escalate")
        val dataset = rig.create()
        // One receipt per write, so the drain of the stop takes several.
        val collector = DurableCollector(dataset, iexConfig, rig.admission, DurableCollectorLimits(),
            DurableEvidenceWriter(dataset, iexConfig, rig.admission, maxBatchReceipts = 1))
        collector.begin("S1")
        repeat(4) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
        var writes = 0
        var interrupted: DurableStop? = null
        dataset.probe = {
            // The second write is one of the stop's drain.
            if (it == CrashPoint.DURING_TRANSACTION && ++writes == 2) interrupted = collector.askFrom("other", "interrupt", 1_400)
        }
        val stop = collector.stop(stamp(1_300))
        dataset.probe = null
        assertTrue(interrupted!!.busy)
        assertEquals(CollectorState.FAILED, stop.state)
        assertTrue(stop.recorded, "$stop")
        assertEquals(2L, rig.count("raw_receipts"))
        val record = dataset.records()!!.single()
        assertEquals(SessionEventKind.FAILED, record.ended)
        assertEquals(2L, record.diagnostics!!.discardedFrames)
        assertAccounted(listOf(record), 4)
    }

    @Test fun `repeated and weaker requests change nothing and an interruption is never weakened`() {
        val rig = rig("repeated")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        repeat(2) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
        val answers = mutableListOf<DurableStop>()
        dataset.probe = {
            if (it == CrashPoint.BEFORE_PENDING && answers.isEmpty()) {
                for (call in listOf("stop", "stop", "interrupt", "stop", "interrupt")) {
                    answers += collector.askFrom("other", call, 1_200)
                }
            }
        }
        val batch = collector.processBatch(stamp(1_200))
        dataset.probe = null
        assertEquals(5, answers.size)
        assertTrue(answers.all { it.busy && !it.recorded && it.state != CollectorState.STOPPED }, "$answers")
        assertTrue(batch.ended)
        assertEquals(0L, rig.count("raw_receipts"))
        assertEquals(SessionEventKind.FAILED, dataset.records()!!.single().ended)
        // Asked again after the end: it answers what happened and records nothing more.
        val generation = rig.reference().anchor.generation
        val later = collector.stop(stamp(1_300))
        assertEquals(CollectorState.FAILED, later.state)
        assertTrue(later.recorded)
        assertEquals(CollectorPhase.FAILED, later.phase)
        assertEquals(generation, rig.reference().anchor.generation)
    }

    @Test fun `a stop is not reported stopped before its end is durable`() {
        val rig = rig("durable-stop")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        val seen = mutableListOf<Pair<CollectorPhase, CollectionPhase>>()
        dataset.probe = {
            seen += collector.phase to collector.readiness(runtimeApproved = true, simulated = true).phase
        }
        val stop = collector.stop(stamp(1_200))
        dataset.probe = null
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.all { it.first == CollectorPhase.STOPPING && it.second == CollectionPhase.STOPPING }, "$seen")
        assertEquals(CollectorPhase.STOPPED, stop.phase)
        assertEquals(CollectorState.STOPPED, stop.state)
        assertEquals(CollectionPhase.STOPPED, collector.readiness(runtimeApproved = true, simulated = true).phase)
    }

    @Test fun `an end that cannot be recorded reads reconciliation required, never stopped`() {
        val rig = rig("unrecorded-end")
        var armed = false
        val faults = object : TrustedReferenceStore by rig.references {
            override fun replace(expected: TrustedReference, next: TrustedReference): ReferenceWrite =
                if (armed && next.pending != null) { armed = false; ReferenceWrite.NOT_WRITTEN }
                else rig.references.replace(expected, next)
        }
        val dataset = rig.create(store = faults)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        armed = true
        val stop = collector.stop(stamp(1_100))
        assertFalse(stop.recorded)
        assertEquals(CollectorState.FAILED, stop.state)
        assertEquals(CollectorPhase.RECONCILIATION_REQUIRED, stop.phase)
        val card = VelaCollectionReadinessPresentation.model(
            collector.readiness(runtimeApproved = true, simulated = true), startConnected = true, stopConnected = true)
        assertEquals(VelaCollectionReadinessContent.review, card.status)
        assertFalse(card.startEnabled)
        val again = collector.stop(stamp(1_200))
        assertFalse(again.recorded)
        assertEquals(CollectorPhase.RECONCILIATION_REQUIRED, again.phase)
        assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY),
            collector.start(request("S2"), stamp(1_200)))
        assertTrue(collector.recover(stamp(1_300)) is RecoveryOutcome.Recovered)
        assertEquals(CollectorPhase.IDLE, collector.phase)
        collector.begin("S2", 1_300)
    }

    @ParameterizedTest
    @CsvSource("AFTER_PENDING,stop", "AFTER_COMMIT,stop", "AFTER_COMMIT,interrupt", "BEFORE_ANCHOR,interrupt")
    fun `an unknown outcome met with a request keeps the barrier`(point: CrashPoint, call: String) {
        val rig = rig("unknown-$point-$call")
        val dataset = rig.create()
        val collector = rig.collector(dataset, DurableCollectorLimits(maxBatchFrames = 1))
        collector.begin("S1")
        repeat(3) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
        var asked: DurableStop? = null
        dataset.probe = {
            if (it == point && asked == null) {
                asked = collector.askFrom("other", call, 1_300)
                throw IllegalStateException("injected")
            }
        }
        val batch = collector.processBatch(stamp(1_300))
        dataset.probe = null
        assertTrue(asked!!.busy)
        assertTrue(batch.ended); assertFalse(batch.recorded)
        assertEquals(CollectorFrameDisposition.UNCONFIRMED, batch.frames.first().disposition)
        assertEquals(CollectorPhase.RECONCILIATION_REQUIRED, collector.phase)
        assertNotNull(rig.reference().pending, "no request clears an unresolved write")
        assertEquals(DurableState.UNRESOLVED_OPERATION, dataset.status().state)
        assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY),
            rig.collector(dataset).start(request("S2"), stamp(1_300)))
        rig.processDeath()
        val owner = rig.open()
        assertEquals(DurableState.UNRESOLVED_OPERATION, owner.status().state)
        assertEquals(ResolveOutcome.RESOLVED, owner.resolve(owner.reconcile()))
        assertTrue(rig.collector(owner).recover(stamp(1_400)) is RecoveryOutcome.Recovered)
        assertEquals(DurableState.READY, owner.status().state)
    }

    @Test fun `a delivery offered while the end is being recorded is answered by no session`() {
        val rig = rig("offer-end")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        var answered: CollectorOffer? = null
        var asked = false
        dataset.probe = {
            if (it == CrashPoint.DURING_TRANSACTION) {
                asked = true
                answered = collector.offer(input(candle(18), 1_100))
            }
        }
        assertTrue(collector.stop(stamp(1_100)).recorded)
        dataset.probe = null
        assertTrue(asked)
        assertNull(answered, "an answer here would be missing from the record")
        assertEquals(1L, dataset.records()!!.single().diagnostics!!.offered)
    }

    /** N24: a process failure met while a delivery is offered is reviewed once the next call ends the run. */
    @Test fun `a failure of the process while a delivery arrives ends the run and requires review`() {
        val rig = rig("offer-error")
        val dataset = rig.create()
        var fail = false
        val source = TrustedTimeSource {
            if (fail) { fail = false; throw AssertionError("injected") }
            rig.clock.source.latestSample()
        }
        val collector = DurableCollector(dataset, iexConfig, TimeAdmission(testPolicy, source, rig.clock.monotonic))
        collector.begin("S1")
        rig.clock.now.set(1_100)
        fail = true
        assertThrows(AssertionError::class.java) { collector.offer(input(candle(17), 1_100)) }
        val batch = collector.processBatch(stamp(1_100))
        assertTrue(batch.ended && batch.recorded, "$batch")
        assertEquals(DurableState.REVIEW_REQUIRED, dataset.status().state)
        assertTrue(dataset.records()!!.single().diagnostics!!.processingAborted)
        assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY),
            collector.start(request("S2"), stamp(1_200)))
    }

    @Test fun `nothing a finished run left behind reaches a later one`() {
        val rig = rig("obsolete")
        val dataset = rig.create()
        val writer = DurableEvidenceWriter(dataset, iexConfig, rig.admission)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.interrupt(stamp(1_100))
        assertNull(collector.offer(input(candle(17), 1_100)))
        assertNull(collector.connectionLost(stamp(1_100)))
        assertNull(collector.connectionRecovered(stamp(1_100)))
        assertNull(collector.connectionStatus())
        assertTrue(collector.processBatch(stamp(1_100)).frames.isEmpty())
        collector.begin("S2", 1_200)
        rig.clock.now.set(1_200)
        assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.RECONCILIATION_PENDING),
            writer.write(IngestSessionId("S1"), IngestSequence(0), 0, candle(17), stamp(1_200), stamp(1_200)))
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.store(rig, candle(18), 1_200).disposition)
        assertEquals(listOf("S2"), rig.rows("raw_receipts").map { it["session_id"] })
    }

    @Test fun `a start and a stop made together leave one of the two orders`() {
        val outcomes = HashMap<String, Int>()
        val rig = rig("together")
        val dataset = rig.create()
        repeat(60) { round ->
            val collector = rig.collector(dataset)
            val barrier = CyclicBarrier(2)
            var started: DurableStart? = null
            var stopped: DurableStop? = null
            val at = 1_000L + round
            rig.clock.now.set(at)
            val first = thread(isDaemon = true) {
                barrier.await(10, TimeUnit.SECONDS)
                started = collector.start(request("R$round"), stamp(at))
            }
            val second = thread(isDaemon = true) {
                barrier.await(10, TimeUnit.SECONDS)
                // Some rounds give the start time to finish, so every order is met.
                if (round % 3 == 0) Thread.sleep(25L * (round % 7))
                stopped = collector.stop(stamp(at))
            }
            first.join(20_000); second.join(20_000)
            assertFalse(first.isAlive || second.isAlive)
            val stop = stopped!!
            val start = started!!
            val running = collector.currentSession != null
            val outcome = when {
                // The stop came first: it found nothing, and the start is an ordinary one.
                stop.state == null && start is DurableStart.Started && running -> "stop-first"
                // The stop reached the start: nothing is left running.
                start == DurableStart.Refused(DurableStartRefusal.TERMINATED_WHILE_STARTING) && !running -> "during"
                // The start finished first and the stop ended its session.
                start is DurableStart.Started && !running && stop.recorded -> "start-first"
                else -> fail<String>("round $round: $start $stop running=$running")
            }
            outcomes.merge(outcome, 1, Int::plus)
            if (running) assertTrue(collector.stop(stamp(at)).recorded)
            assertEquals(emptyList<IngestSessionId>(), dataset.status().openSessions, "round $round")
        }
        println("V2_START_STOP $outcomes")
    }

    @ParameterizedTest
    @ValueSource(strings = ["stop", "interrupt"])
    fun `a request at any moment of a moving collection accounts for every delivery`(call: String) {
        val moments = HashMap<Int, Int>()
        for (round in 0 until 60) {
            val random = java.util.Random(round * 1_103L + call.length)
            val rig = rig("random-$call-$round")
            val dataset = rig.create()
            val collector = rig.collector(dataset, DurableCollectorLimits(
                CollectorLimits(maxQueuedFrames = 8, maxQueuedChars = 262_144, maxRecordedEvents = 4_000,
                    maxAcceptedReceipts = 64, batched = true), 1 + random.nextInt(4), 3_000, 3L + random.nextInt(8)))
            collector.begin("run")
            val at = 2_000L
            rig.clock.now.set(at)
            val asked = AtomicBoolean()
            val returned = AtomicBoolean()
            var answered = 0L
            var accepted = 0L
            var acceptedAfter = 0
            val producer = thread(isDaemon = true) {
                for (index in 0 until 600) {
                    val late = returned.get()
                    val offer = collector.offer(input(quote(bid = "1.${index + 1}", time = minuteText(30)), at))
                        ?: break
                    answered++
                    if (offer.status == CollectorOfferStatus.QUEUED) { accepted++; if (late) acceptedAfter++ }
                    if (index % 3 == 0) Thread.sleep(2)
                }
            }
            var answer: DurableStop? = null
            val requester = thread(isDaemon = true) {
                Thread.sleep(random.nextInt(500).toLong())
                asked.set(true)
                answer = collector.ask(call, at)
                returned.set(true)
            }
            val deadline = System.nanoTime() + 30 * SECOND
            while (System.nanoTime() < deadline && !(returned.get() && collector.currentSession == null)) {
                collector.processBatch(stamp(at))
            }
            requester.join(20_000); producer.join(20_000)
            assertFalse(requester.isAlive || producer.isAlive, "round $round")
            assertNull(collector.currentSession, "round $round: the request was lost, answered $answer")
            assertEquals(0, acceptedAfter, "round $round: accepted after the request returned")
            assertEquals(emptyList<IngestSessionId>(), dataset.status().openSessions, "round $round")
            val records = dataset.records()!!
            assertTrue(records.all { it.ended != null }, "round $round $records")
            assertAccounted(records, answered)
            val stored = rig.count("raw_receipts")
            val discarded = records.sumOf { it.diagnostics!!.discardedFrames }
            assertEquals(accepted, stored + discarded, "round $round")
            if (call == "stop") assertEquals(0L, discarded, "round $round: a stop writes what it accepted")
            moments.merge(records.size, 1, Int::plus)
        }
        println("V2_RANDOM_REQUEST call=$call sessionsPerRun=$moments")
        assertTrue(moments.keys.any { it > 1 }, "no run moved to another session: $moments")
    }

    @Test fun `every phase is shown truthfully`() {
        val text = VelaCollectionReadinessContent
        fun card(session: SessionReadiness?) = VelaCollectionReadinessPresentation.model(CollectionReadiness.assess(
            CollectionFacts(DatasetReadiness.VERIFIED, session, clockUsable = true, runtimeApproved = true,
                simulated = true)), startConnected = true, stopConnected = true)
        assertEquals(text.notStarted, card(null).status)
        assertEquals(text.preparing, card(SessionReadiness.PREPARING).status)
        assertEquals(text.active, card(SessionReadiness.ACTIVE).status)
        for (running in listOf(SessionReadiness.PREPARING, SessionReadiness.ACTIVE, SessionReadiness.ROTATING)) {
            assertTrue(card(running).stopEnabled, "$running"); assertFalse(card(running).startEnabled, "$running")
        }
        assertEquals(text.rotating, card(SessionReadiness.ROTATING).status)
        for ((ending, status) in listOf(SessionReadiness.STOP_REQUESTED to text.stopRequested,
            SessionReadiness.STOPPING to text.stopping)) {
            val shown = card(ending)
            assertEquals(status, shown.status)
            assertNotEquals(text.stopped, shown.status)
            assertFalse(shown.stopEnabled); assertFalse(shown.startEnabled)
            assertEquals(text.alreadyStopping, shown.stopUnavailableReason)
            assertEquals(text.notEnded, shown.startUnavailableReason)
            assertEquals(text.nextStopping, shown.nextStep)
        }
        assertEquals(text.stopped, card(SessionReadiness.STOPPED).status)
        assertEquals(text.review, card(SessionReadiness.FAILED).status)
        assertEquals(text.sessionFailed, card(SessionReadiness.FAILED).startUnavailableReason)
        // Something to review never hides that a run is still going.
        for (dataset in listOf(DatasetReadiness.REVIEW_REQUIRED, DatasetReadiness.UNRESOLVED_OPERATION,
            DatasetReadiness.RECOVERY_REQUIRED, DatasetReadiness.INTEGRITY_VIOLATION,
            DatasetReadiness.INTEGRITY_UNVERIFIED)) {
            for (session in SessionReadiness.values()) {
                val shown = VelaCollectionReadinessPresentation.model(CollectionReadiness.assess(
                    CollectionFacts(dataset, session, clockUsable = true, runtimeApproved = true)), true, true)
                assertEquals(text.review, shown.status, "$dataset $session")
                assertEquals(session.running, shown.stopEnabled, "$dataset $session")
                if (session.running) assertNotEquals(text.nothingRunning, shown.stopUnavailableReason)
                if (session.ending) assertEquals(text.alreadyStopping, shown.stopUnavailableReason)
            }
        }
    }
}
