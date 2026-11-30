package com.vela.android.lab.core.marketdataset.runtime.phase3a7

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.vela.android.lab.core.marketdataset.collector.CollectorFrameDisposition
import com.vela.android.lab.core.marketdataset.collector.CollectorTransition
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.durable.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.integrity.ReferenceLoad
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.storage.*
import java.io.File
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * PREPARED, not run: the durable path on Android storage, on disposable datasets with synthetic evidence and a stated
 * test time. Crashes are simulated at protocol points; no process is killed and no power is lost.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase3a7DurableRuntimeTest {
    private class SimulatedCrash : Error()

    private lateinit var sandbox: Phase3a7Sandbox
    private val rigs = mutableListOf<Phase3a7Dataset>()
    private val readers = mutableListOf<MarketDatasetReader>()

    @Before fun prepare() { sandbox = Phase3a7Sandbox() }

    @After fun clean() {
        readers.forEach { it.close() }
        rigs.forEach { it.close() }
        sandbox.close()
    }

    private fun rig(name: String) = Phase3a7Dataset(sandbox, name).also { rigs += it }

    private fun repository(rig: Phase3a7Dataset): MarketHistoryRepository {
        val reader = (rig.reader() as MarketReaderOpen.Opened).reader.also { readers += it }
        return MarketHistoryRepository(reader)
    }

    private fun request() = SnapshotRequest(setOf(Phase3a7Fixtures.source), null,
        MarketTimeRange(Phase3a7Fixtures.time(0), Phase3a7Fixtures.time(36_000)), Phase3a7Fixtures.time(1_000_000),
        QualityPolicyVersion(5), DatasetSchemaVersion(1), ParserVersion(1), CanonicalizationVersion(1))

    private fun collect(rig: Phase3a7Dataset, dataset: DurableDataset, session: String, from: Long, count: Int) {
        val collector = rig.collector(dataset)
        rig.begin(collector, session, from * 60)
        for (minute in from until from + count) {
            collector.offer(rig.input(Phase3a7Fixtures.bar(minute), (minute + 1) * 60))
        }
        var committed = 0
        repeat(count + 1) { committed += collector.processBatch(Phase3a7Fixtures.time((from + count + 1) * 60)).frames
            .count { it.disposition == CollectorFrameDisposition.COMMITTED } }
        assertEquals(count, committed)
        assertTrue(collector.stop(Phase3a7Fixtures.time((from + count + 1) * 60)).recorded)
    }

    @Test fun a_collectionCommitsRecordsAndReadsBack() {
        val rig = rig("collect")
        val dataset = rig.create()
        collect(rig, dataset, "S1", 1, 200)
        val record = dataset.records()!!.single()
        assertEquals(200L, record.committedReceipts)
        assertEquals(DurableSessionQuality.RECORDED_WITHOUT_PROBLEMS, record.quality)
        val repository = repository(rig)
        val snapshot = (repository.capture(request()) as HistoryResult.Complete).value
        assertEquals(200, snapshot.bars.size)
        collect(rig, dataset, "S2", 300, 5)
        assertEquals(snapshot.bars, (repository.load(snapshot.snapshot) as HistoryResult.Complete).value.bars)
    }

    @Test fun b_anAlterationFromOutsideIsRefused() {
        val rig = rig("altered")
        collect(rig, rig.create(), "S1", 1, 5)
        rig.closeOwners()
        SQLiteDatabase.openDatabase(rig.database.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            val trigger = MarketDatasetSchemaV2.triggers.getValue("raw_receipts_update_blocked")
            db.execSQL("DROP TRIGGER raw_receipts_update_blocked")
            db.execSQL("UPDATE raw_receipts SET available_sec=available_sec+1 WHERE sequence=0")
            db.execSQL(trigger)
        }
        val read = repository(rig).sessions()
        assertTrue("$read", read is HistoryResult.IntegrityFailure)
        assertEquals(DurableState.INTEGRITY_VIOLATION, rig.open().status().state)
    }

    @Test fun c_everyProtocolInterruptionRecovers() {
        for (point in CrashPoint.values()) {
            val rig = rig("crash-${point.ordinal}")
            val dataset = rig.create()
            val collector = rig.collector(dataset)
            rig.begin(collector, "S1", 60)
            collector.offer(rig.input(Phase3a7Fixtures.bar(1), 120))
            dataset.probe = {
                if (it == point) {
                    // A dead process writes nothing more, whatever code still runs while the test unwinds.
                    rig.references.beforePublish = { throw SimulatedCrash() }
                    throw SimulatedCrash()
                }
            }
            try { collector.processBatch(Phase3a7Fixtures.time(120)); fail("$point did not interrupt") }
            catch (_: SimulatedCrash) { }
            rig.closeOwners()
            rig.references.beforePublish = null
            val owner = rig.open()
            val pending = point != CrashPoint.BEFORE_PENDING && point != CrashPoint.AFTER_ANCHOR
            val committed = point >= CrashPoint.AFTER_COMMIT
            if (pending) {
                assertEquals("$point", DurableState.UNRESOLVED_OPERATION, owner.status().state)
                val report = owner.reconcile()
                assertEquals("$point", if (committed) ReconciliationOutcome.CONFIRMED_COMMITTED
                    else ReconciliationOutcome.CONFIRMED_NOT_COMMITTED, report.outcome)
                assertEquals(ResolveOutcome.RESOLVED, owner.resolve(report))
            }
            assertEquals("$point", DurableState.OPEN_SESSIONS, owner.status().state)
            assertEquals("$point", RecoveryOutcome.Recovered(listOf(IngestSessionId("S1"))),
                owner.recoverInterruptedSessions(Phase3a7Fixtures.time(180)))
            assertEquals("$point", DurableState.READY, owner.status().state)
            assertEquals("$point", if (committed) 1L else 0L, owner.status().storedReceipts)
            rig.closeOwners()
        }
    }

    @Test fun d_aSecondOwnerIsRefused() {
        val rig = rig("owner")
        rig.create()
        assertEquals(DurableOpen.Refused(DurableRefusal.OWNED_ELSEWHERE), rig.tryOpen())
        rig.closeOwners()
        assertTrue(rig.tryOpen() is DurableOpen.Opened)
    }

    @Test fun e_aBusyDatabaseIsARefusalThatLeavesNothingUnresolved() {
        val rig = rig("busy")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        rig.begin(collector, "S1", 60)
        SQLiteDatabase.openDatabase(rig.database.path, null, SQLiteDatabase.OPEN_READWRITE).use { blocker ->
            dataset.probe = { if (it == CrashPoint.BEFORE_TRANSACTION) blocker.beginTransactionNonExclusive() }
            collector.offer(rig.input(Phase3a7Fixtures.bar(1), 120))
            val frame = collector.processBatch(Phase3a7Fixtures.time(120)).frames.single()
            println("PHASE_3A7_BUSY disposition=${frame.disposition} reason=${frame.reason}")
            if (blocker.inTransaction()) blocker.endTransaction()
            dataset.probe = null
            assertEquals("$frame", CollectorFrameDisposition.REJECTED, frame.disposition)
            assertEquals("$frame", QualityReason.STORAGE_BUSY, frame.reason)
            assertNull((rig.references.load() as ReferenceLoad.Loaded).reference.pending)
            // A confirmed refusal blocks nothing: the session continues.
            collector.offer(rig.input(Phase3a7Fixtures.bar(2), 180))
            assertEquals(CollectorFrameDisposition.COMMITTED,
                collector.processBatch(Phase3a7Fixtures.time(180)).frames.single().disposition)
        }
    }

    /** Two committed bars in a collector that continues in a new session at its next call. */
    private fun due(rig: Phase3a7Dataset, dataset: DurableDataset): DurableCollector {
        val collector = rig.collector(dataset, DurableCollectorLimits(rotateAtReceipts = 2))
        rig.begin(collector, "S1", 60)
        for (minute in 1L..2L) {
            collector.offer(rig.input(Phase3a7Fixtures.bar(minute), (minute + 1) * 60))
            assertEquals(CollectorFrameDisposition.COMMITTED,
                collector.processBatch(Phase3a7Fixtures.time((minute + 1) * 60)).frames.single().disposition)
        }
        return collector
    }

    @Test fun g_aRequestDuringAMoveToANewSessionEndsTheCollection() {
        for (interrupt in listOf(false, true)) {
            val rig = rig("move-$interrupt")
            val dataset = rig.create()
            val collector = due(rig, dataset)
            var busy: Boolean? = null
            dataset.probe = {
                if (it == CrashPoint.BEFORE_PENDING && busy == null) {
                    val other = thread {
                        val at = Phase3a7Fixtures.time(240)
                        busy = (if (interrupt) collector.interrupt(at) else collector.stop(at)).busy
                    }
                    other.join(20_000)
                    assertFalse("the request waited", other.isAlive)
                }
            }
            val batch = collector.processBatch(Phase3a7Fixtures.time(240))
            dataset.probe = null
            assertEquals(true, busy)
            assertTrue("$batch", batch.ended && batch.recorded)
            assertNull(collector.currentSession)
            val record = dataset.records()!!.single()
            assertEquals(if (interrupt) SessionEventKind.FAILED else SessionEventKind.STOPPED, record.ended)
            assertNull((rig.references.load() as ReferenceLoad.Loaded).reference.pending)
            rig.closeOwners()
        }
    }

    @Test fun h_aLostConnectionIsKeptByTheNewSession() {
        val rig = rig("connection")
        val dataset = rig.create()
        val collector = due(rig, dataset)
        assertEquals(CollectorTransition.APPLIED, collector.connectionLost(Phase3a7Fixtures.time(200)))
        assertEquals(IngestSessionId("S1"), collector.processBatch(Phase3a7Fixtures.time(240)).rotatedFrom)
        assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(Phase3a7Fixtures.time(260)))
        assertTrue(collector.stop(Phase3a7Fixtures.time(300)).recorded)
        val records = dataset.records()!!
        assertEquals(2, records.size)
        assertTrue("$records", records.all { it.quality != DurableSessionQuality.RECORDED_WITHOUT_PROBLEMS &&
            it.connectionLossRecorded })
        assertEquals(1L, records.sumOf { it.diagnostics!!.connectionInterruptions })
    }

    @Test fun i_theWriterStopsWithinWhatItsVerifierAccepts() {
        val capacity = DurableCapacity(generations = 4)
        val rig = rig("capacity")
        val collector = rig.collector(rig.create(capacity))
        rig.begin(collector, "S1", 60)
        val answers = (1L..3L).map { minute ->
            collector.offer(rig.input(Phase3a7Fixtures.bar(minute), (minute + 1) * 60))
            collector.processBatch(Phase3a7Fixtures.time((minute + 1) * 60)).frames.single().reason
        }
        assertEquals(listOf(null, null, QualityReason.DATASET_CAPACITY), answers)
        rig.closeOwners()
        val owner = rig.open(capacity)
        assertEquals(DurableState.READY, owner.status().state)
        assertTrue(owner.status().capacityExhausted)
        assertEquals(4L, owner.status().generation)
        assertEquals(SessionEventKind.FAILED, owner.records()!!.single().ended)
    }

    @Test fun f_theReferenceSurvivesReopeningAndLeftovers() {
        val rig = rig("reference")
        collect(rig, rig.create(), "S1", 1, 3)
        rig.closeOwners()
        val directory = sandbox.file("reference-integrity")
        val record = directory.listFiles().orEmpty().single { it.name.endsWith(".vtr") }
        // What an interrupted replacement would leave behind. It is never read as the record.
        File(directory, record.name.removeSuffix(".vtr") + ".next").writeText("partial")
        val before = rig.references.load()
        assertEquals(DurableState.READY, rig.open().status().state)
        assertNotEquals(before, rig.references.load())
        assertTrue(rig.references.load() is ReferenceLoad.Loaded)
    }
}
