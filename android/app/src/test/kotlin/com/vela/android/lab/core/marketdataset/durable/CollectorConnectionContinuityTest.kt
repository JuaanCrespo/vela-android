package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.stamp
import com.vela.android.lab.core.marketdataset.integrity.*
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * 3.a.7-R1, B9 and N21. Three things are kept apart: a change that happened (the answer), a change that is recorded
 * (the session's events) and what the record's quality shows. Every frame is a synthetic fixture.
 */
internal class CollectorConnectionContinuityTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private val rotating = DurableCollectorLimits(rotateAtReceipts = 1)

    private fun DurableRig.changes(session: String) =
        rows("session_events", "WHERE session_id='$session' ORDER BY event_number")
            .filter { it["kind"]!!.startsWith("CONNECTION") }.map { "${it["kind"]}${if (it["detail"]!!.endsWith(";inherited")) "*" else ""}" }

    private fun DurableDataset.record(id: String) = records()!!.single { it.session == IngestSessionId(id) }

    /** Stores one bar in the active session and moves the run to a new one. */
    private fun DurableCollector.move(rig: DurableRig, minute: Long) {
        store(rig, candle(minute), minute * 60 + 100)
        assertNotNull(processBatch(stamp(minute * 60 + 100)).rotatedFrom)
    }

    @Test fun `several losses and recoveries across several sessions`() {
        val rig = rig("cycles")
        val dataset = rig.create()
        val collector = rig.collector(dataset, rotating)
        collector.begin("S")
        collector.move(rig, 17)                                                   // S closes clean
        assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_150)))
        collector.move(rig, 20)                                                   // S~1 closes during the outage
        collector.move(rig, 21)                                                   // S~2 lives inside the outage
        assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(stamp(1_400)))
        collector.move(rig, 24)                                                   // S~3 sees the recovery
        collector.move(rig, 25)                                                   // S~4 is clean
        assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_700)))
        assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(stamp(1_710)))
        collector.move(rig, 30)                                                   // S~5 sees a whole cycle
        collector.store(rig, candle(31), 2_000)                                   // S~6 is clean
        assertTrue(collector.stop(stamp(2_000)).recorded)
        assertEquals(listOf(emptyList(), listOf("CONNECTION_LOST"), listOf("CONNECTION_LOST*"),
            listOf("CONNECTION_LOST*", "CONNECTION_RECOVERED"), emptyList(),
            listOf("CONNECTION_LOST", "CONNECTION_RECOVERED"), emptyList<String>()),
            listOf("S", "S~1", "S~2", "S~3", "S~4", "S~5", "S~6").map { rig.changes(it) })
        val affected = setOf("S~1", "S~2", "S~3", "S~5")
        for (record in dataset.records()!!) {
            assertEquals(if (record.session.value in affected) DurableSessionQuality.PROBLEMS_RECORDED
                else DurableSessionQuality.RECORDED_WITHOUT_PROBLEMS, record.quality, "${record.session} $record")
        }
        // Two losses happened. Inheriting one counts nothing again.
        assertEquals(2L, dataset.records()!!.sumOf { it.diagnostics!!.connectionInterruptions })
        assertEquals(2L, dataset.records()!!.sumOf { it.diagnostics!!.inheritedInterruptions })
    }

    @ParameterizedTest
    @CsvSource("BEFORE_PENDING,loss", "AFTER_PENDING,loss", "DURING_TRANSACTION,loss", "AFTER_COMMIT,loss",
        "AFTER_ANCHOR,loss", "BEFORE_PENDING,recovery", "AFTER_PENDING,recovery", "DURING_TRANSACTION,recovery",
        "AFTER_COMMIT,recovery", "AFTER_ANCHOR,recovery", "BEFORE_PENDING,both", "DURING_TRANSACTION,both",
        "AFTER_ANCHOR,both")
    fun `a change while the new session is being recorded is lost by neither`(point: CrashPoint, change: String) {
        val rig = rig("during-$point-$change")
        val dataset = rig.create()
        val collector = rig.collector(dataset, DurableCollectorLimits(rotateAtReceipts = 2))
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        collector.store(rig, candle(18), 1_200)
        if (change == "recovery") {
            assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_210)))
        }
        var done = false
        // The first operation after the waiting changes are recorded is the one naming the new session.
        var skip = if (change == "recovery") 1 else 0
        dataset.probe = {
            if (it == point && !done) {
                if (skip > 0) skip-- else {
                    done = true
                    if (change != "recovery") assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_220)))
                    if (change != "loss") assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(stamp(1_230)))
                }
            }
        }
        val batch = collector.processBatch(stamp(1_250))
        dataset.probe = null
        assertTrue(done)
        assertEquals(IngestSessionId("S1"), batch.rotatedFrom, "$batch")
        collector.processBatch(stamp(1_260))
        assertEquals(change == "loss", collector.connectionStatus()!!.connected == false)
        if (change == "loss") {
            assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(stamp(1_900)))
        }
        assertTrue(collector.stop(stamp(1_950)).recorded)
        // Every change is among the events of one of the two sessions, in order, and counted once.
        val events = rig.changes("S1") + rig.changes("S1~1")
        assertEquals(listOf("CONNECTION_LOST", "CONNECTION_RECOVERED"), events.filterNot { it.endsWith("*") }, "$events")
        assertEquals(1L, dataset.records()!!.sumOf { it.diagnostics!!.connectionInterruptions })
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, dataset.record("S1~1").quality, "$events")
        assertEquals(DurableState.READY, dataset.status().state)
    }

    @Test fun `a repeated report and a recovery nobody reported change nothing`() {
        val rig = rig("duplicates")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        assertEquals(ConnectionStatus(null, 0, 0), collector.connectionStatus())
        assertEquals(CollectorTransition.REJECTED_INVALID_STATE, collector.connectionRecovered(stamp(1_100)))
        // A session degraded by its data has not lost its connection.
        collector.store(rig, "unreadable", 1_100)
        assertEquals(CollectorTransition.REJECTED_INVALID_STATE, collector.connectionRecovered(stamp(1_110)))
        assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_120)))
        assertEquals(CollectorTransition.REJECTED_INVALID_STATE, collector.connectionLost(stamp(1_130)))
        assertEquals(ConnectionStatus(false, 1, 0), collector.connectionStatus())
        assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(stamp(1_140)))
        assertEquals(CollectorTransition.REJECTED_INVALID_STATE, collector.connectionRecovered(stamp(1_150)))
        assertTrue(collector.stop(stamp(1_200)).recorded)
        assertEquals(listOf("CONNECTION_LOST", "CONNECTION_RECOVERED"), rig.changes("S1"))
        assertEquals(1L, dataset.record("S1").diagnostics!!.connectionInterruptions)
    }

    @Test fun `a loss reported while starting belongs to the first session`() {
        val rig = rig("starting")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        var answer: CollectorTransition? = null
        dataset.probe = {
            if (it == CrashPoint.BEFORE_PENDING && answer == null) answer = collector.connectionLost(stamp(1_000))
        }
        collector.begin("S1")
        dataset.probe = null
        assertEquals(CollectorTransition.APPLIED, answer)
        assertEquals(false, collector.connectionStatus()!!.connected)
        collector.processBatch(stamp(1_010))
        assertEquals(listOf("CONNECTION_LOST"), rig.changes("S1"))
        assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(stamp(1_020)))
        assertTrue(collector.stop(stamp(1_030)).recorded)
        assertEquals(listOf("CONNECTION_LOST", "CONNECTION_RECOVERED"), rig.changes("S1"))
        assertEquals(1L, dataset.record("S1").diagnostics!!.connectionInterruptions)
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, dataset.record("S1").quality)
    }

    @Test fun `changes beyond the queue are counted and the ones before them keep their order`() {
        val rig = rig("overflow")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        repeat(40) {
            assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_100L + 2 * it)))
            assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(stamp(1_101L + 2 * it)))
        }
        assertEquals(ConnectionStatus(true, 64, 16), collector.connectionStatus())
        assertTrue(collector.stop(stamp(1_300)).recorded)
        val rows = rig.rows("session_events", "WHERE session_id='S1' ORDER BY event_number")
            .filter { it["kind"]!!.startsWith("CONNECTION") }
        assertEquals((1_100L until 1_164L).map { it.toString() }, rows.map { it["claimed_sec"] })
        val record = dataset.record("S1")
        assertEquals(40L, record.diagnostics!!.connectionInterruptions)
        assertEquals(16L, record.diagnostics!!.unrecordedConnectionChanges)
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, record.quality)
    }

    @ParameterizedTest
    @ValueSource(strings = ["stop", "interrupt"])
    fun `a request while a change is being recorded keeps the change`(call: String) {
        val rig = rig("journal-$call")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.connectionLost(stamp(1_100))
        var asked: DurableStop? = null
        dataset.probe = {
            if (it == CrashPoint.DURING_TRANSACTION && asked == null) {
                asked = if (call == "stop") collector.stop(stamp(1_110)) else collector.interrupt(stamp(1_110))
            }
        }
        val batch = collector.processBatch(stamp(1_110))
        dataset.probe = null
        assertTrue(asked!!.busy)
        assertTrue(batch.ended && batch.recorded, "$batch")
        assertEquals(listOf("CONNECTION_LOST"), rig.changes("S1"))
        val record = dataset.record("S1")
        assertEquals(if (call == "stop") SessionEventKind.STOPPED else SessionEventKind.FAILED, record.ended)
        assertEquals(0L, record.diagnostics!!.unrecordedConnectionChanges)
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, record.quality)
    }

    @ParameterizedTest
    @ValueSource(strings = ["AFTER_PENDING", "AFTER_COMMIT"])
    fun `a change whose record fails is never counted as stored and the run then ends`(point: CrashPoint) {
        val rig = rig("unconfirmed-$point")
        val dataset = rig.create()
        var armed = false
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.connectionLost(stamp(1_100))
        dataset.probe = { if (it == point && !armed) { armed = true; throw IllegalStateException("injected") } }
        assertThrows(IllegalStateException::class.java) { collector.processBatch(stamp(1_110)) }
        dataset.probe = null
        assertEquals(DurableState.UNRESOLVED_OPERATION, dataset.status().state)
        assertEquals(1, collector.connectionStatus()!!.waiting, "it is not counted as recorded")
        assertNotNull(rig.reference().pending)
        // Nothing can be written any more, so the next call ends the run even with nothing queued.
        val next = collector.processBatch(stamp(1_120))
        assertTrue(next.ended, "$next"); assertFalse(next.recorded)
        assertEquals(CollectorPhase.RECONCILIATION_REQUIRED, collector.phase)
        assertNotNull(rig.reference().pending)
    }

    @Test fun `a change answered as unconfirmed ends the run and survives no further write`() {
        val rig = rig("unconfirmed-answer")
        var lose = false
        val faults = object : TrustedReferenceStore by rig.references {
            override fun replace(expected: TrustedReference, next: TrustedReference): ReferenceWrite =
                if (lose && expected.pending != null && next.pending == null) { lose = false; ReferenceWrite.UNKNOWN }
                else rig.references.replace(expected, next)
        }
        val dataset = rig.create(store = faults)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        collector.connectionLost(stamp(1_110))
        lose = true
        collector.deliver(rig, candle(18), 1_200)
        val batch = collector.processBatch(stamp(1_200))
        assertTrue(batch.ended, "$batch"); assertFalse(batch.recorded)
        assertEquals(CollectorPhase.RECONCILIATION_REQUIRED, collector.phase)
        assertEquals(1L, rig.count("raw_receipts"), "nothing is written after an unconfirmed record")
        assertEquals(DurableState.UNRESOLVED_OPERATION, dataset.status().state)
    }

    @Test fun `a restart keeps what was recorded and a new run knows nothing of the connection`() {
        val rig = rig("restart")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.connectionLost(stamp(1_100))
        collector.processBatch(stamp(1_100))
        rig.processDeath()
        val owner = rig.open()
        val next = rig.collector(owner)
        assertNull(next.connectionStatus())
        assertTrue(next.recover(stamp(1_200)) is RecoveryOutcome.Recovered)
        val record = owner.record("S1")
        assertEquals(DurableSessionQuality.REVIEW_REQUIRED, record.quality)
        assertTrue(record.connectionLossRecorded)
        next.begin("S2", 1_300)
        assertEquals(ConnectionStatus(null, 0, 0), next.connectionStatus())
        assertEquals(CollectorTransition.REJECTED_INVALID_STATE, next.connectionRecovered(stamp(1_310)))
    }

    @Test fun `a loss among the events shows whatever the diagnostics say`() {
        val rig = rig("events-only")
        val dataset = rig.create()
        val session = rig.collector(dataset).begin("S1")
        val clean = DurableDiagnostics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, emptyMap(), false, false, false)
        for ((number, kind, detail) in listOf(Triple(2L, SessionEventKind.CONNECTION_LOST, "connection-v1"),
            Triple(3L, SessionEventKind.STOPPED, clean.encode()))) {
            assertTrue(dataset.commit(DurableOperation(OperationKind.SESSION_EVENT, session,
                events = listOf(SessionEvent(session, number, kind, stamp(1_100), detail)))) is CommitOutcome.Committed)
        }
        val record = dataset.record("S1")
        assertFalse(record.diagnostics!!.hasProblems)
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, record.quality)
    }

    @Test fun `diagnostics read back exactly in both versions`() {
        val plain = DurableDiagnostics(3, 1, 0, 1, 0, 1, 0, 1, 0, 0, 0, 0, 0, 0, 0, emptyMap(), false, false, false)
        assertTrue(plain.encode().startsWith("durable-diagnostics-v1;"))
        assertEquals(plain, DurableDiagnostics.decode(plain.encode()))
        val connected = plain.copy(inheritedInterruptions = 1, unrecordedConnectionChanges = 2)
        assertTrue(connected.encode().startsWith("durable-diagnostics-v2;"))
        assertEquals(connected, DurableDiagnostics.decode(connected.encode()))
        // A second version record that says nothing new is not one this application writes.
        assertNull(DurableDiagnostics.decode(plain.encode().replace("durable-diagnostics-v1", "durable-diagnostics-v2")))
        assertTrue(connected.hasProblems)
        assertEquals(connected, (plain + connected) - plain)
    }
}
