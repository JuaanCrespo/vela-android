package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.readiness.*
import com.vela.android.lab.core.marketdataset.storage.IngestSessionRegistration
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * 3.a.7-R1, B10: nothing is acknowledged beyond what the verifiers of the dataset accept, a session can always be ended,
 * and an exhausted dataset stays readable. Limits are lowered for the test; every frame is a synthetic fixture.
 *
 * With the ledger limit L, a session start is generation 1, each processed batch one more, and one generation is kept
 * for the end of every open session.
 */
internal class CollectorCapacityTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun request(id: String) = CollectorSessionRequest(IngestSessionId(id), iexConfig.source, iexConfig.assetClass,
        listOf("SPY"))

    private fun generations(limit: Long) = DurableCapacity(generations = limit)

    /** Stores one bar per call until one is refused or the run ends; the number acknowledged. */
    private fun DurableCollector.fill(rig: DurableRig, from: Long = 17, most: Int = 1_000): Int {
        var acknowledged = 0
        for (minute in from until from + most) {
            if (currentSession == null) break
            val result = store(rig, candle(minute), minute * 60 + 100)
            if (result.disposition != CollectorFrameDisposition.COMMITTED) {
                assertEquals(QualityReason.DATASET_CAPACITY, result.reason)
                break
            }
            acknowledged++
        }
        return acknowledged
    }

    /** The dataset reads, verifies and reopens within the same limits it was written with. */
    private fun assertReadable(rig: DurableRig, capacity: DurableCapacity, receipts: Long,
        limits: HistoryLimits = HistoryLimits()): DurableDataset {
        assertEquals(receipts, rig.count("raw_receipts"))
        val sessions = rig.repository(limits, capacity).sessions()
        assertTrue(sessions is HistoryResult.Complete, "$sessions")
        if (receipts > 0) {
            val captured = rig.repository(limits, capacity).capture(durableRequest())
            assertEquals(receipts.toInt(), captured.value().evidence.size)
        }
        rig.processDeath()
        val owner = rig.open(capacity = capacity)
        assertEquals(DurableState.READY, owner.status().state, "${owner.status()}")
        return owner
    }

    @Test fun `production limits are the maxima of the verifiers`() {
        val production = DurableCapacity()
        assertEquals(LedgerAudit.MAX_GENERATIONS, production.generations)
        assertEquals(HistoryLimits().maxVerifiedRows.toLong(), production.evidenceRows)
        assertEquals(HistoryLimits().maxSessions.toLong(), production.sessions)
        assertThrows(IllegalArgumentException::class.java) { generations(LedgerAudit.MAX_GENERATIONS + 1) }
        assertThrows(IllegalArgumentException::class.java) {
            DurableCapacity(evidenceRows = HistoryLimits().maxVerifiedRows + 1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DurableCapacity(sessions = HistoryLimits().maxSessions + 1L)
        }
    }

    @ParameterizedTest
    @ValueSource(longs = [2, 3, 19, 20, 21])
    fun `the ledger never passes the limit and the last session is still ended`(limit: Long) {
        val rig = rig("ledger-$limit")
        val capacity = generations(limit)
        val dataset = rig.create(capacity = capacity)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        val acknowledged = collector.fill(rig)
        // Generation 1 is the start and the last one the end: the others hold one acknowledged batch each.
        assertEquals(limit - 2, acknowledged.toLong())
        assertNull(collector.currentSession)
        assertEquals(limit, rig.reference().anchor.generation)
        assertNull(rig.reference().pending)
        assertEquals(CollectorPhase.FAILED, collector.phase)
        val record = dataset.records()!!.single()
        assertEquals(SessionEventKind.FAILED, record.ended)
        assertTrue(record.diagnosticsFinal)
        assertEquals(1L, record.diagnostics!!.reasons[QualityReason.DATASET_CAPACITY])
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, record.quality)
        assertTrue(dataset.status().capacityExhausted)
        assertEquals(DurableStart.Refused(DurableStartRefusal.CAPACITY_EXHAUSTED),
            collector.start(request("S2"), stamp(90_000)))
        assertEquals(limit, rig.reference().anchor.generation, "a refusal writes nothing")
        val card = collector.readiness(runtimeApproved = true, simulated = true)
        assertTrue(ReadinessBlocker.CAPACITY_EXHAUSTED in card.blockers, "${card.blockers}")
        assertFalse(card.canStart)
        val reopened = assertReadable(rig, capacity, limit - 2)
        assertTrue(reopened.status().capacityExhausted)
        assertEquals(DurableStart.Refused(DurableStartRefusal.CAPACITY_EXHAUSTED),
            rig.collector(reopened).start(request("S3"), stamp(90_000)))
    }

    @Test fun `a limit of one admits no session at all`() {
        val rig = rig("one")
        val dataset = rig.create(capacity = generations(1))
        assertTrue(dataset.status().capacityExhausted)
        assertEquals(DurableStart.Refused(DurableStartRefusal.CAPACITY_EXHAUSTED),
            rig.collector(dataset).start(request("S1"), stamp(1_000)))
        assertEquals(0L, rig.reference().anchor.generation)
        assertEquals(0L, rig.count("ingest_sessions"))
    }

    @Test fun `a verifier with a smaller limit refuses what a larger one accepted`() {
        val rig = rig("control")
        val dataset = rig.create(capacity = generations(8))
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.fill(rig)
        assertTrue(rig.repository(capacity = generations(8)).sessions() is HistoryResult.Complete)
        assertEquals(HistoryResult.Unavailable(HistoryUnavailableReason.UNVERIFIABLE_INTEGRITY),
            rig.repository(capacity = generations(7)).sessions())
    }

    @ParameterizedTest
    @CsvSource("stop,false", "interrupt,false", "stop,true", "interrupt,true")
    fun `a request at the limit is recorded in the generation kept for it`(call: String, queued: Boolean) {
        val rig = rig("end-$call-$queued")
        val capacity = generations(6)
        val dataset = rig.create(capacity = capacity)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        repeat(4) { collector.store(rig, candle(17L + it), 1_100L + it * 60) }
        assertEquals(5L, rig.reference().anchor.generation, "no room is left for evidence")
        if (queued) collector.deliver(rig, candle(30), 2_000)
        val end = if (call == "stop") collector.stop(stamp(2_000)) else collector.interrupt(stamp(2_000))
        assertTrue(end.recorded, "$end")
        assertEquals(6L, rig.reference().anchor.generation)
        val record = dataset.records()!!.single()
        // A stop asks for the queued delivery to be written, which no longer fits: the session failed and says why.
        val stopped = call == "stop" && !queued
        assertEquals(if (stopped) SessionEventKind.STOPPED else SessionEventKind.FAILED, record.ended)
        assertEquals(if (stopped) CollectorState.STOPPED else CollectorState.FAILED, end.state)
        if (call == "stop" && queued) {
            assertEquals(QualityReason.DATASET_CAPACITY, end.frames.single().reason)
        }
        assertEquals(if (queued) 5L else 4L, record.diagnostics!!.offered)
        assertReadable(rig, capacity, 4)
    }

    @ParameterizedTest
    @ValueSource(longs = [4, 5, 6, 7])
    fun `a rotation near the limit either moves to a session that can be ended or ends the run`(limit: Long) {
        val rig = rig("rotation-$limit")
        val capacity = generations(limit)
        val dataset = rig.create(capacity = capacity)
        val collector = rig.collector(dataset, DurableCollectorLimits(rotateAtReceipts = 2))
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        collector.store(rig, candle(18), 1_200)
        val batch = collector.processBatch(stamp(1_300))
        // The new session needs its own generation and one kept for its end.
        val rotated = limit >= 5
        assertEquals(rotated, batch.rotatedFrom != null, "$batch")
        assertEquals(!rotated, batch.ended)
        assertEquals(!rotated, batch.capacityExhausted)
        if (rotated) collector.fill(rig, from = 30)
        if (collector.currentSession != null) collector.stop(stamp(90_000))
        val records = dataset.records()!!
        assertTrue(records.all { it.ended != null }, "$records")
        assertTrue(rig.reference().anchor.generation <= limit)
        assertEquals(emptyList<IngestSessionId>(), dataset.status().openSessions)
        assertEquals(if (rotated) listOf("S1", "S1~1") else listOf("S1"), records.map { it.session.value })
        assertReadable(rig, capacity, 2 + maxOf(0, limit - 5))
    }

    @ParameterizedTest
    @ValueSource(longs = [4, 5, 6])
    fun `a connection change near the limit is recorded or counted`(limit: Long) {
        val rig = rig("connection-$limit")
        val capacity = generations(limit)
        val dataset = rig.create(capacity = capacity)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        collector.store(rig, candle(18), 1_200)
        assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_210)))
        val batch = collector.processBatch(stamp(1_210))
        // At five the change fits and the diagnostics that follow it do not; at six both fit.
        val recorded = limit >= 5
        val continues = limit >= 6
        assertEquals(!continues, batch.ended, "$batch")
        assertEquals(!continues, batch.capacityExhausted)
        if (continues) assertTrue(collector.stop(stamp(1_220)).recorded)
        val record = dataset.records()!!.single()
        assertEquals(if (continues) SessionEventKind.STOPPED else SessionEventKind.FAILED, record.ended)
        assertEquals(1L, record.diagnostics!!.connectionInterruptions)
        assertEquals(if (recorded) 0L else 1L, record.diagnostics!!.unrecordedConnectionChanges)
        assertEquals(recorded, record.connectionLossRecorded)
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, record.quality)
        assertReadable(rig, capacity, 2)
    }

    @ParameterizedTest
    @CsvSource("BEFORE_TRANSACTION,false", "AFTER_COMMIT,true", "BEFORE_ANCHOR,true")
    fun `an unknown outcome at the limit can be reconciled and recovered`(point: CrashPoint, stored: Boolean) {
        val rig = rig("unknown-$point")
        val capacity = generations(4)
        val dataset = rig.create(capacity = capacity)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        // The last batch that fits.
        dataset.probe = { if (it == point) throw IllegalStateException("injected") }
        assertEquals(CollectorFrameDisposition.UNCONFIRMED, collector.store(rig, candle(18), 1_200).disposition)
        dataset.probe = null
        assertEquals(CollectorPhase.RECONCILIATION_REQUIRED, collector.phase)
        rig.processDeath()
        val owner = rig.open(capacity = capacity)
        val report = owner.reconcile()
        assertEquals(if (stored) ReconciliationOutcome.CONFIRMED_COMMITTED
            else ReconciliationOutcome.CONFIRMED_NOT_COMMITTED, report.outcome)
        assertEquals(ResolveOutcome.RESOLVED, owner.resolve(report))
        assertEquals(RecoveryOutcome.Recovered(listOf(IngestSessionId("S1"))),
            rig.collector(owner).recover(stamp(1_300)))
        assertTrue(rig.reference().anchor.generation <= 4)
        assertEquals(DurableState.READY, owner.status().state)
        assertReadable(rig, capacity, if (stored) 2 else 1)
    }

    @Test fun `control operations that change only the reference stay possible when the ledger is full`() {
        val rig = rig("control-full")
        val capacity = generations(2)
        val dataset = rig.create(capacity = capacity)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        assertTrue(collector.stop(stamp(1_100)).recorded)
        assertEquals(2L, rig.reference().anchor.generation)
        assertTrue(dataset.requireReview(ReviewReason.PROCESSING_ABORTED, null))
        assertTrue(dataset.acknowledgeReview())
        assertEquals(ResolveOutcome.RESOLVED, dataset.resolve(dataset.reconcile()))
        assertEquals(2L, rig.reference().anchor.generation)
        assertEquals(DurableState.READY, dataset.status().state)
    }

    @Test fun `evidence rows are counted exactly as the history reads count them`() {
        val mixed = rig("rows-measured")
        val measured = mixed.create()
        mixed.collectMixed(measured)
        val tables = listOf("ingest_sessions", "session_high_water", "raw_receipts", "canonical_revisions",
            "bar_lineage", "bar_quality_flags")
        val rows = tables.sumOf { mixed.count(it) }
        assertTrue(mixed.repository(HistoryLimits(maxVerifiedRows = rows.toInt())).sessions() is HistoryResult.Complete)
        assertEquals(HistoryResult.CapacityExceeded(HistoryCapacity.VERIFIED_ROWS),
            mixed.repository(HistoryLimits(maxVerifiedRows = rows.toInt() - 1)).sessions())
        // Written with exactly that room, the same collection fits to the last row, counted by the writer as it goes.
        val exact = rig("rows-exact")
        val capacity = DurableCapacity(evidenceRows = rows)
        val dataset = exact.create(capacity = capacity)
        exact.collectMixed(dataset)
        assertEquals(rows, tables.sumOf { exact.count(it) })
        assertTrue(dataset.status().capacityExhausted)
        assertReadable(exact, capacity, 6, HistoryLimits(maxVerifiedRows = rows.toInt()))
        // One row less, and the delivery that needed it is refused whole.
        val short = rig("rows-short")
        val less = DurableCapacity(evidenceRows = rows - 1)
        val owner = short.create(capacity = less)
        val collector = short.collector(owner)
        collector.begin("S1")
        collector.store(short, candle(17, "2.00"), 1_100)
        collector.store(short, candle(17, "3", "u"), 1_160)
        collector.store(short, quote(time = minuteText(17)), 1_165)
        collector.store(short, """{"T":"t","S":"SPY","p":1,"s":1,"i":7,"t":"${minuteText(17)}"}""", 1_170)
        collector.store(short, candle(17, "3", "u"), 1_180)
        val refused = collector.store(short, candle(18, "2.5"), 1_200)
        assertEquals(QualityReason.DATASET_CAPACITY, refused.reason)
        assertEquals(5L, short.count("raw_receipts"))
        assertReadable(short, less, 5, HistoryLimits(maxVerifiedRows = rows.toInt() - 1))
    }

    /** What the history reads count, as stored now. */
    private fun DurableRig.evidenceRows() = listOf("ingest_sessions", "session_high_water", "raw_receipts",
        "canonical_revisions", "bar_lineage", "bar_quality_flags").sumOf { count(it) }

    @ParameterizedTest
    @ValueSource(longs = [-1, 0, 1])
    fun `a batch that does not fit is refused whole`(beyond: Long) {
        // The room three new bars take in one session, measured on a dataset with no lowered limit.
        val measured = rig("batch-measured-$beyond")
        val unlimited = measured.collector(measured.create())
        unlimited.begin("S1")
        repeat(3) { unlimited.deliver(measured, candle(17L + it), 1_100L + it * 60) }
        unlimited.processBatch(stamp(1_300))
        val needed = measured.evidenceRows()
        val limit = needed + beyond
        val rig = rig("batch-$beyond")
        val capacity = DurableCapacity(evidenceRows = limit)
        val dataset = rig.create(capacity = capacity)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        repeat(3) { collector.deliver(rig, candle(17L + it), 1_100L + it * 60) }
        val batch = collector.processBatch(stamp(1_300))
        val fits = beyond >= 0
        assertEquals(List(3) { if (fits) CollectorFrameDisposition.COMMITTED else CollectorFrameDisposition.REJECTED },
            batch.frames.map { it.disposition })
        if (!fits) assertTrue(batch.frames.all { it.reason == QualityReason.DATASET_CAPACITY }, "$batch")
        assertEquals(!fits, batch.ended)
        assertEquals(!fits, batch.capacityExhausted)
        if (fits) assertTrue(collector.stop(stamp(1_300)).recorded)
        assertEquals(3L, dataset.records()!!.single().diagnostics!!.offered)
        assertEquals(if (fits) needed else 2L, rig.evidenceRows(), "nothing partial is stored")
        assertReadable(rig, capacity, if (fits) 3 else 0, HistoryLimits(maxVerifiedRows = limit.toInt()))
    }

    @Test fun `the session limit of the history reads is never passed, by starts or by rotation`() {
        val rig = rig("sessions")
        val capacity = DurableCapacity(sessions = 3)
        val dataset = rig.create(capacity = capacity)
        val collector = rig.collector(dataset, DurableCollectorLimits(rotateAtReceipts = 1))
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        assertTrue(collector.stop(stamp(1_100)).recorded)
        collector.begin("S2", 1_200)
        collector.store(rig, candle(18), 1_200)
        assertEquals(IngestSessionId("S2"), collector.processBatch(stamp(1_250)).rotatedFrom)
        collector.store(rig, candle(19), 1_300)
        // A fourth session does not fit: the run ends instead of continuing.
        val batch = collector.processBatch(stamp(1_350))
        assertTrue(batch.ended && batch.capacityExhausted, "$batch")
        assertEquals(3L, rig.count("ingest_sessions"))
        assertEquals(DurableStart.Refused(DurableStartRefusal.CAPACITY_EXHAUSTED),
            collector.start(request("S4"), stamp(1_400)))
        assertReadable(rig, capacity, 3, HistoryLimits(maxSessions = 3))
    }

    @Test fun `a competing operation is admitted only after the one before it is counted`() {
        val rig = rig("competing")
        val capacity = generations(4)
        val dataset = rig.create(capacity = capacity)
        val collector = rig.collector(dataset)
        val session = collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        // One generation is free beside the one kept for the end.
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        dataset.probe = {
            if (it == CrashPoint.DURING_TRANSACTION) { dataset.probe = null; inside.countDown(); release.await(30, TimeUnit.SECONDS) }
        }
        collector.deliver(rig, candle(18), 1_200)
        var first: DurableBatch? = null
        val writing = thread(isDaemon = true) { first = collector.processBatch(stamp(1_200)) }
        assertTrue(inside.await(20, TimeUnit.SECONDS))
        var second: CommitOutcome? = null
        val competing = thread(isDaemon = true) {
            second = dataset.commit(DurableOperation(OperationKind.SESSION_EVENT, session,
                events = listOf(SessionEvent(session, 2, SessionEventKind.CHECKPOINT, stamp(1_200), "x"))))
        }
        release.countDown()
        writing.join(20_000); competing.join(20_000)
        assertFalse(writing.isAlive || competing.isAlive)
        assertEquals(CollectorFrameDisposition.COMMITTED, first!!.frames.single().disposition)
        assertEquals(CommitOutcome.RolledBack(CommitRefusal.CAPACITY), second)
        assertEquals(3L, rig.reference().anchor.generation)
        assertTrue(collector.stop(stamp(1_300)).recorded)
        assertReadable(rig, capacity, 2)
    }

    @Test fun `an import is bounded like any other operation`() {
        val rig = rig("import")
        val capacity = DurableCapacity(sessions = 1)
        val dataset = rig.create(DatasetOrigin.V1_IMPORT_EXPERIMENT, capacity = capacity)
        fun import(id: String) = dataset.commit(DurableOperation(OperationKind.IMPORT, IngestSessionId(id),
            sessions = listOf(IngestSessionRegistration(IngestSessionId(id), iexConfig.source))))
        assertEquals(CommitOutcome.Committed(1), import("A"))
        assertEquals(CommitOutcome.RolledBack(CommitRefusal.CAPACITY), import("B"))
        assertEquals(1L, rig.count("ingest_sessions"))
        assertNull(rig.reference().pending)
        assertTrue(rig.repository(HistoryLimits(maxSessions = 1), capacity).sessions() is HistoryResult.Complete)
    }

    @Test fun `the writer used on its own is refused at the limit and stores nothing`() {
        val rig = rig("writer")
        val capacity = generations(3)
        val dataset = rig.create(capacity = capacity)
        val session = rig.collector(dataset).begin("S1")
        val writer = DurableEvidenceWriter(dataset, iexConfig, rig.admission)
        rig.clock.now.set(2_000)
        fun write(sequence: Long, minute: Long) = writer.write(session, IngestSequence(sequence), 0, candle(minute),
            stamp(minute * 60 + 100), stamp(minute * 60 + 100))
        assertTrue(write(0, 17) is EvidenceWriteResult.Committed)
        assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.DATASET_CAPACITY), write(1, 18))
        assertEquals(1L, rig.count("raw_receipts"))
        assertNull(rig.reference().pending)
        assertEquals(DurableState.READY, dataset.status().state)
    }

    @Test fun `no operation of any kind passes the ledger limit`() {
        val rig = rig("kinds")
        val capacity = generations(2)
        val dataset = rig.create(capacity = capacity)
        val session = rig.collector(dataset).begin("S1")
        fun event(kind: SessionEventKind) = listOf(SessionEvent(session, 2, kind, stamp(1_100), "x"))
        assertEquals(CommitOutcome.RolledBack(CommitRefusal.CAPACITY), dataset.commit(DurableOperation(
            OperationKind.SESSION_EVENT, session, events = event(SessionEventKind.CHECKPOINT))))
        val next = IngestSessionId("S1~1")
        assertEquals(CommitOutcome.RolledBack(CommitRefusal.CAPACITY), dataset.commit(DurableOperation(
            OperationKind.SESSION_START, next, sessions = listOf(IngestSessionRegistration(next, iexConfig.source)),
            events = event(SessionEventKind.ROTATED) +
                SessionEvent(next, 0, SessionEventKind.STARTED, stamp(1_100), "x"), predecessor = session)))
        assertEquals(1L, rig.reference().anchor.generation)
        assertNull(rig.reference().pending)
        // Ending the open session is what the kept generation is for.
        assertEquals(CommitOutcome.Committed(2), dataset.commit(DurableOperation(OperationKind.SESSION_EVENT, session,
            events = event(SessionEventKind.STOPPED))))
        assertEquals(CommitOutcome.RolledBack(CommitRefusal.CAPACITY), dataset.commit(DurableOperation(
            OperationKind.SESSION_START, next, sessions = listOf(IngestSessionRegistration(next, iexConfig.source)),
            events = listOf(SessionEvent(next, 0, SessionEventKind.STARTED, stamp(1_200), "x")))))
        assertReadable(rig, capacity, 0)
    }
}
