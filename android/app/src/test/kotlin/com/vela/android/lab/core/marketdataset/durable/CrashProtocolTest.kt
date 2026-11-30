package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * 3.a.7: the crash-state matrix of the durable commit protocol, its reconciliation and recovery. A crash is an Error at
 * one point of the protocol followed by closing every object, which releases locks and connections and writes nothing.
 * SQLite rolls an open transaction back; no real power loss is simulated.
 */
internal class CrashProtocolTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun request(id: String) = CollectorSessionRequest(IngestSessionId(id), iexConfig.source, iexConfig.assetClass,
        listOf("SPY"))

    private fun pending(point: CrashPoint) = point != CrashPoint.BEFORE_PENDING && point != CrashPoint.AFTER_ANCHOR

    /** One session with one committed bar, then a second bar interrupted at [point]. */
    private fun interrupted(point: CrashPoint): DurableRig {
        val rig = rig(point.name)
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        dataset.probe = {
            if (it == point) {
                // A dead process writes nothing more, whatever code still runs while the test unwinds.
                rig.references.beforePublish = { throw SimulatedCrash() }
                throw SimulatedCrash()
            }
        }
        collector.deliver(rig, candle(18), 1_200)
        assertThrows(SimulatedCrash::class.java) { collector.processBatch(stamp(1_200)) }
        if (pending(point)) assertEquals(DurableState.UNRESOLVED_OPERATION, dataset.status().state, "$point in memory")
        rig.processDeath()
        rig.references.beforePublish = null
        return rig
    }

    private fun applied(point: CrashPoint) = point >= CrashPoint.AFTER_COMMIT

    @ParameterizedTest
    @EnumSource(CrashPoint::class)
    fun `every interruption recovers to a state that is never healthy while unresolved`(point: CrashPoint) {
        val rig = interrupted(point)
        val pendingExpected = pending(point)
        // A new process, writer and collector.
        val dataset = rig.open()
        val collector = rig.collector(dataset)
        val state = dataset.status()
        val refused = collector.start(request("S2"), stamp(1_300))
        assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY), refused, "$point")
        if (pendingExpected) {
            assertEquals(DurableState.UNRESOLVED_OPERATION, state.state, "$point")
            assertNotNull(state.pendingOperation)
            assertNull(state.storedReceipts, "$point: no count while unresolved")
            assertNull(dataset.records())
            assertTrue(dataset.recoverInterruptedSessions(stamp(1_300)) is RecoveryOutcome.Refused, "$point")
            assertFalse(dataset.acknowledgeReview())
            // A writer built over the new owner refuses without touching storage.
            val writer = DurableEvidenceWriter(dataset, iexConfig, rig.admission)
            assertEquals(SessionAvailability.RECONCILIATION_REQUIRED, writer.sessionAvailability(IngestSessionId("S3")))
            val direct = writer.write(IngestSessionId("S1"), IngestSequence(5), 0, candle(19), stamp(1_300), stamp(1_300))
            assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.RECONCILIATION_PENDING), direct)
            // Reading is refused too: nothing may present a state with an unresolved operation.
            rig.repository().sessions().assertUnavailable(HistoryUnavailableReason.RECONCILIATION_REQUIRED)
            val before = rig.dump()
            val referenceBefore = rig.reference()
            val report = dataset.reconcile()
            assertEquals(if (applied(point)) ReconciliationOutcome.CONFIRMED_COMMITTED
                else ReconciliationOutcome.CONFIRMED_NOT_COMMITTED, report.outcome, "$point")
            assertEquals(IngestSessionId("S1"), report.sessionId)
            assertEquals(1L, report.firstSequence); assertEquals(1, report.receiptCount)
            assertEquals(before, rig.dump(), "$point: reconciliation changed the database")
            assertEquals(referenceBefore, rig.reference(), "$point: reconciliation changed the reference")
            assertEquals(ResolveOutcome.RESOLVED, dataset.resolve(report))
        } else {
            assertEquals(DurableState.OPEN_SESSIONS, state.state, "$point")
            assertEquals(ReconciliationOutcome.NOTHING_PENDING, dataset.reconcile().outcome)
        }
        // The interrupted session is never continued: it is recovered explicitly, and only then may another start.
        assertEquals(DurableState.OPEN_SESSIONS, dataset.status().state, "$point")
        assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY),
            rig.collector(dataset).start(request("S2"), stamp(1_300)))
        assertEquals(RecoveryOutcome.Recovered(listOf(IngestSessionId("S1"))), dataset.recoverInterruptedSessions(stamp(1_300)))
        assertEquals(DurableState.READY, dataset.status().state)
        val committed = if (applied(point)) 2L else 1L
        assertEquals(committed, rig.count("raw_receipts"), "$point")
        assertEquals(committed, dataset.status().storedReceipts)
        val record = dataset.records()!!.single()
        assertEquals(SessionEventKind.INTERRUPTED, record.ended)
        assertEquals(DurableSessionQuality.REVIEW_REQUIRED, record.quality)
        assertEquals(committed, record.committedReceipts)
        assertNull(record.diagnostics, "$point: nothing was recorded, so nothing is claimed")
        // The same identity is terminal.
        assertEquals(DurableStart.Refused(DurableStartRefusal.REQUEST_REFUSED, CollectorStartRejection.SESSION_ID_ALREADY_PERSISTED),
            rig.collector(dataset).start(request("S1"), stamp(1_300)))
        val next = rig.collector(dataset)
        next.begin("S2", 1_300)
        assertEquals(CollectorFrameDisposition.COMMITTED, next.store(rig, candle(21), 1_340).disposition)
        assertTrue(next.stop(stamp(1_340)).recorded)
        val history = rig.repository().capture(durableRequest()).value()
        assertEquals(if (applied(point)) listOf(17L, 18L, 21L) else listOf(17L, 21L),
            history.bars.map { it.identity.startTime.epochSecond / 60 }, "$point")
        println("V2_CRASH_MATRIX point=$point pending=$pendingExpected committed=${applied(point)} recovered=true")
    }

    @Test fun `an interrupted reference replacement leaves one complete version`() {
        // 1: while recording the pending operation. 2: while advancing the anchor.
        for (target in 1..2) {
            val rig = rig("reference-$target")
            val dataset = rig.create()
            val collector = rig.collector(dataset)
            collector.begin("S1")
            var writes = 0
            rig.references.beforePublish = { if (++writes >= target) throw SimulatedCrash() }
            collector.deliver(rig, candle(17), 1_100)
            assertThrows(SimulatedCrash::class.java) { collector.processBatch(stamp(1_100)) }
            rig.references.beforePublish = null
            rig.processDeath()
            val owner = rig.open()
            if (target == 1) {
                assertEquals(DurableState.OPEN_SESSIONS, owner.status().state, "the database was never touched")
                assertEquals(0L, rig.count("raw_receipts"))
            } else {
                assertEquals(DurableState.UNRESOLVED_OPERATION, owner.status().state)
                val report = owner.reconcile()
                assertEquals(ReconciliationOutcome.CONFIRMED_COMMITTED, report.outcome)
                assertEquals(ResolveOutcome.RESOLVED, owner.resolve(report))
                assertEquals(1L, rig.count("raw_receipts"))
            }
        }
    }

    @Test fun `a reference that cannot be written before the operation means nothing is written`() {
        val rig = rig("not-written")
        val faults = FaultyReferences(rig.references)
        val dataset = rig.create(store = faults)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        faults.next = ReferenceWrite.NOT_WRITTEN
        val result = collector.store(rig, candle(17), 1_100)
        assertEquals(CollectorFrameDisposition.REJECTED, result.disposition)
        assertEquals(QualityReason.STORAGE_FAILURE, result.reason)
        assertEquals(0L, rig.count("raw_receipts"))
        assertNull(rig.reference().pending)
        assertEquals(DurableState.READY, dataset.status().state)
    }

    @Test fun `an unconfirmed reference advance leaves a committed operation pending until reconciled`() {
        val rig = rig("advance-unknown")
        val faults = FaultyReferences(rig.references)
        val dataset = rig.create(store = faults)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        // The pending record is stored; the advance is not, and its caller cannot know that.
        faults.skip = 1
        faults.next = ReferenceWrite.UNKNOWN
        val result = collector.store(rig, candle(17), 1_100)
        assertEquals(CollectorFrameDisposition.UNCONFIRMED, result.disposition)
        assertEquals(DurableState.UNRESOLVED_OPERATION, dataset.status().state)
        assertEquals(1L, rig.count("raw_receipts"))
        val report = dataset.reconcile()
        assertEquals(ReconciliationOutcome.CONFIRMED_COMMITTED, report.outcome)
        assertEquals(ResolveOutcome.RESOLVED, dataset.resolve(report))
        assertEquals(DurableState.OPEN_SESSIONS, dataset.status().state)
    }

    /** The real connection; the chosen evidence transaction commits and its acknowledgement is lost. */
    private class LosingConnection(private val inner: MarketSqlConnection) : MarketSqlConnection by inner {
        var lose = false
        private var inserted = false
        override fun execute(sql: String, arguments: List<String?>) {
            inner.execute(sql, arguments)
            if (sql.startsWith("INSERT INTO raw_receipts")) inserted = true
        }
        override fun <T> transaction(block: () -> T): T {
            inserted = false
            val result = inner.transaction(block)
            if (lose && inserted) { lose = false; throw IllegalStateException("injected: committed, acknowledgement lost") }
            return result
        }
    }

    @Test fun `a lost commit acknowledgement is unknown, never a rollback, and survives a restart`() {
        val rig = rig("lost-ack")
        var connection: LosingConnection? = null
        rig.storage.wrap = { LosingConnection(it).also { wrapped -> connection = wrapped } }
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        connection!!.lose = true
        val result = collector.store(rig, candle(17), 1_100)
        assertEquals(CollectorFrameDisposition.UNCONFIRMED, result.disposition)
        assertNotNull(rig.reference().pending)
        // Nothing may write again: not this collector, not a new writer on this owner.
        assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY),
            collector.start(request("S2"), stamp(1_200)))
        assertNull(collector.offer(input(candle(18), 1_200)), "the failed session takes no more input")
        rig.processDeath()
        rig.storage.wrap = { it }
        val owner = rig.open()
        assertEquals(DurableState.UNRESOLVED_OPERATION, owner.status().state)
        assertEquals(ReconciliationOutcome.CONFIRMED_COMMITTED, owner.reconcile().outcome)
        assertEquals(1L, rig.count("raw_receipts"))
    }

    @Test fun `a pending operation that storage contradicts is an integrity failure and stays pending`() {
        val rig = interrupted(CrashPoint.AFTER_COMMIT)
        assertEquals(1, rig.damage("raw_receipts", "UPDATE raw_receipts SET available_sec=available_sec+1 WHERE sequence=1"))
        val owner = rig.open()
        val report = owner.reconcile()
        assertEquals(ReconciliationOutcome.INTEGRITY_FAILURE, report.outcome)
        assertEquals(ResolveOutcome.NOT_PERMITTED, owner.resolve(report))
        assertNotNull(rig.reference().pending, "the pending operation is not discarded")
        assertEquals(DurableState.INTEGRITY_VIOLATION, owner.status().state)
    }

    @Test fun `a busy database leaves reconciliation unresolved and a stale report is refused`() {
        val rig = interrupted(CrashPoint.AFTER_COMMIT)
        rig.storage.busyTimeout = 0
        val owner = rig.open()
        DriverManager.getConnection("jdbc:sqlite:${rig.storage.file.toAbsolutePath()}").use { blocker ->
            blocker.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            val report = owner.reconcile()
            assertEquals(ReconciliationOutcome.STILL_UNRESOLVED, report.outcome)
            assertEquals(ResolveOutcome.NOT_PERMITTED, owner.resolve(report))
            blocker.createStatement().use { it.execute("ROLLBACK") }
        }
        val report = owner.reconcile()
        assertEquals(ReconciliationOutcome.CONFIRMED_COMMITTED, report.outcome)
        assertEquals(ResolveOutcome.CHANGED, owner.resolve(report.copy(operationId = MarketFingerprint("0".repeat(64)))))
        assertEquals(ResolveOutcome.CHANGED, owner.resolve(report.copy(referenceRevision = 1)))
        assertEquals(ResolveOutcome.CHANGED,
            owner.resolve(report.copy(outcome = ReconciliationOutcome.CONFIRMED_NOT_COMMITTED)))
        assertNotNull(rig.reference().pending)
        assertEquals(ResolveOutcome.RESOLVED, owner.resolve(report))
        assertNull(rig.reference().pending)
    }

    @Test fun `a busy database before the write is a confirmed rollback and clears the pending operation`() {
        val rig = rig("busy")
        rig.storage.busyTimeout = 0
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        val blocker = DriverManager.getConnection("jdbc:sqlite:${rig.storage.file.toAbsolutePath()}")
        blocker.use {
            // Held from after the pending record to the end of the attempt.
            dataset.probe = { point ->
                if (point == CrashPoint.BEFORE_TRANSACTION) it.createStatement().use { s -> s.execute("BEGIN IMMEDIATE") }
            }
            val result = collector.store(rig, candle(17), 1_100)
            assertEquals(CollectorFrameDisposition.REJECTED, result.disposition)
            assertEquals(QualityReason.STORAGE_BUSY, result.reason)
            it.createStatement().use { s -> s.execute("ROLLBACK") }
        }
        dataset.probe = null
        assertEquals(0L, rig.count("raw_receipts"))
        assertNull(rig.reference().pending)
        // The session continues: a confirmed refusal advances nothing and blocks nothing.
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.store(rig, candle(18), 1_200).disposition)
        assertEquals(listOf("0"), rig.rows("raw_receipts").map { it["sequence"] })
    }

    @Test fun `a failed statement is a confirmed rollback that leaves nothing pending`() {
        val rig = rig("statement-failure")
        var connection: JdbcMarketConnection? = null
        rig.storage.wrap = { connection = it as JdbcMarketConnection; it }
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        connection!!.failAfterSql = "INSERT INTO commit_ledger"
        val result = collector.store(rig, candle(17), 1_100)
        assertEquals(CollectorFrameDisposition.REJECTED, result.disposition)
        assertEquals(QualityReason.STORAGE_FAILURE, result.reason)
        assertEquals(0L, rig.count("raw_receipts"))
        assertNull(rig.reference().pending)
    }

    @Test fun `processing that fails closed requires review after restart`() {
        val rig = rig("review")
        val dataset = rig.create()
        val collector = DurableCollector(dataset, iexConfig, rig.admission, DurableCollectorLimits(),
            object : BatchEvidenceWriter by DurableEvidenceWriter(dataset, iexConfig, rig.admission) {
                override fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp): FrameInspection =
                    throw StackOverflowError("controlled")
            })
        collector.begin("S1")
        collector.deliver(rig, candle(17), 1_100)
        assertThrows(StackOverflowError::class.java) { collector.processBatch(stamp(1_100)) }
        assertEquals(ReviewReason.PROCESSING_ABORTED, rig.reference().review?.reason)
        rig.processDeath()
        val owner = rig.open()
        assertEquals(DurableState.REVIEW_REQUIRED, owner.status().state)
        assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY),
            rig.collector(owner).start(request("S2"), stamp(1_200)))
        assertFalse(owner.acknowledgeReview(), "an open session is recovered first")
        assertEquals(RecoveryOutcome.Recovered(listOf(IngestSessionId("S1"))), owner.recoverInterruptedSessions(stamp(1_200)))
        assertEquals(DurableState.REVIEW_REQUIRED, owner.status().state)
        assertTrue(owner.acknowledgeReview())
        assertEquals(DurableState.READY, owner.status().state)
    }

    @Test fun `an interrupted creation completes and an unknown database is never adopted`() {
        val rig = rig("creation")
        // The reference was recorded and the process died before the database existed.
        val failing = object : DurableDatasetStorage by rig.storage {
            override fun connect(create: Boolean): MarketSqlConnection = throw SimulatedCrash()
        }
        assertThrows(SimulatedCrash::class.java) {
            DurableDataset.create(failing, rig.references, rig.lock(), rig.datasetId)
        }
        assertEquals(DurableOpen.Refused(DurableRefusal.DATABASE_MISSING), rig.tryOpen())
        assertEquals(DurableState.READY, rig.create().status().state)
        rig.processDeath()
        // A database without a reference, or one of another format, is refused as it is.
        val legacy = rig("legacy")
        MarketDatasetStore.open(JdbcMarketConnection(legacy.storage.file), legacy.datasetId).close()
        val bytes = Files.readAllBytes(legacy.storage.file)
        assertEquals(DurableOpen.Refused(DurableRefusal.REFERENCE_MISSING),
            DurableDataset.create(legacy.storage, legacy.references, legacy.lock(), legacy.datasetId))
        assertArrayEquals(bytes, Files.readAllBytes(legacy.storage.file))
    }

    /** The real file store, answering once with a chosen outcome after [skip] writes without storing that one. */
    private class FaultyReferences(private val real: TrustedReferenceStore) : TrustedReferenceStore by real {
        var next: ReferenceWrite? = null
        var skip = 0
        override fun replace(expected: TrustedReference, next: TrustedReference): ReferenceWrite {
            val fault = this.next
            if (fault != null) {
                if (skip > 0) skip-- else { this.next = null; return fault }
            }
            return real.replace(expected, next)
        }
    }
}
