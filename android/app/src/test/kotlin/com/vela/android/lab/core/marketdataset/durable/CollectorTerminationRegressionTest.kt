package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * 3.a.7-R1, B8 and N19: a stop or interruption belongs to the whole collection, whichever session is receiving input,
 * and a failed session ends the collection. Every case asserts what the dataset holds, not only what was answered.
 * Every frame is a synthetic fixture and every wait is bounded.
 */
class CollectorTerminationRegressionTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun request(id: String) = CollectorSessionRequest(IngestSessionId(id), iexConfig.source, iexConfig.assetClass,
        listOf("SPY"))

    private fun DurableCollector.ask(call: String, at: Long) =
        if (call == "stop") stop(stamp(at)) else interrupt(stamp(at))

    private fun DurableRig.sessions() = rows("ingest_sessions", "ORDER BY session_id").map { it["session_id"] }

    private fun DurableRig.endings() = rows("session_events", "ORDER BY session_id,event_number")
        .filter { SessionEventKind.valueOf(it.getValue("kind")!!).terminal }.map { "${it["session_id"]}:${it["kind"]}" }

    /** Nothing is left running: no further input is queued, written or given a session. */
    private fun assertEnded(rig: DurableRig, dataset: DurableDataset, collector: DurableCollector, at: Long) {
        val sessions = rig.sessions()
        val receipts = rig.count("raw_receipts")
        rig.clock.now.set(maxOf(rig.clock.now.get(), at))
        val offer = collector.offer(input(candle(40), at))
        assertNotEquals(CollectorOfferStatus.QUEUED, offer?.status, "input was accepted after the request")
        assertTrue(collector.processBatch(stamp(at)).frames.isEmpty())
        assertNull(collector.currentSession, "a session is still active")
        assertEquals(sessions, rig.sessions(), "a session was opened afterwards")
        assertEquals(receipts, rig.count("raw_receipts"))
        assertEquals(emptyList<IngestSessionId>(), dataset.status().openSessions, "a recorded session has no end")
    }

    @ParameterizedTest
    @CsvSource("stop,same", "interrupt,same", "stop,other", "interrupt,other")
    fun `a request while the continuation is being recorded ends the collection`(call: String, onThread: String) {
        val rig = rig("rotation-$call-$onThread")
        val dataset = rig.create()
        val collector = rig.collector(dataset, DurableCollectorLimits(rotateAtReceipts = 2))
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        collector.store(rig, candle(18), 1_200)
        val answer = AtomicReference<DurableStop?>()
        dataset.probe = { point ->
            // Nothing is queued, so the first operation announced by this call is the one naming the next session.
            if (point == CrashPoint.BEFORE_PENDING && answer.get() == null) {
                assertEquals(CollectorOfferStatus.QUEUED, collector.deliver(rig, candle(19), 1_260).status)
                if (onThread == "same") answer.set(collector.ask(call, 1_260))
                else thread { answer.set(collector.ask(call, 1_260)) }.join(20_000)
            }
        }
        val batch = collector.processBatch(stamp(1_260))
        dataset.probe = null
        val asked = checkNotNull(answer.get()) { "the request was not made" }
        assertTrue(asked.busy, "$asked")
        assertTrue(batch.ended, "$batch")
        assertEquals(listOf("S1"), rig.sessions(), "no session may be recorded after the request")
        assertEquals(listOf("S1:${if (call == "stop") "STOPPED" else "FAILED"}"), rig.endings())
        // The delivery that was waiting is written by a stop and discarded by an interruption.
        assertEquals(if (call == "stop") 3L else 2L, rig.count("raw_receipts"))
        val diagnostics = dataset.records()!!.single().diagnostics!!
        assertEquals(3L, diagnostics.offered)
        assertEquals(if (call == "stop") 0L else 1L, diagnostics.discardedFrames)
        assertEnded(rig, dataset, collector, 1_320)
    }

    @ParameterizedTest
    @CsvSource("stop,same", "interrupt,same", "stop,other", "interrupt,other")
    fun `a request while the first session is being recorded needs no second call`(call: String, onThread: String) {
        val rig = rig("start-$call-$onThread")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        val answer = AtomicReference<DurableStop?>()
        dataset.probe = { point ->
            if (point == CrashPoint.BEFORE_PENDING && answer.get() == null) {
                if (onThread == "same") answer.set(collector.ask(call, 1_000))
                else thread { answer.set(collector.ask(call, 1_000)) }.join(20_000)
            }
        }
        rig.clock.now.set(1_000)
        val started = collector.start(request("S1"), stamp(1_000))
        dataset.probe = null
        assertTrue(checkNotNull(answer.get()).busy)
        assertTrue(started is DurableStart.Refused, "$started")
        assertEquals(emptyList<String?>(), rig.sessions(), "the start was withdrawn before anything was announced")
        assertEnded(rig, dataset, collector, 1_100)
        // The identity was never used and the next start is an ordinary one.
        collector.begin("S1", 1_100)
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.store(rig, candle(17), 1_200).disposition)
    }

    @ParameterizedTest
    @ValueSource(strings = ["stop", "interrupt"])
    fun `a request after the first session was announced ends that session`(call: String) {
        val rig = rig("start-late-$call")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        var asked: DurableStop? = null
        dataset.probe = { if (it == CrashPoint.DURING_TRANSACTION && asked == null) asked = collector.ask(call, 1_000) }
        // The moment the first session starts receiving, which is after the request.
        var taken: CollectorOffer? = null
        collector.routed = { taken = collector.offer(input(candle(17), 1_000)) }
        rig.clock.now.set(1_000)
        val started = collector.start(request("S1"), stamp(1_000))
        dataset.probe = null
        collector.routed = null
        assertTrue(checkNotNull(asked).busy)
        assertEquals(CollectorOfferStatus.NOT_COLLECTING, taken?.status)
        assertTrue(started is DurableStart.Refused, "$started")
        assertEquals(listOf("S1"), rig.sessions())
        assertEquals(listOf("S1:${if (call == "stop") "STOPPED" else "FAILED"}"), rig.endings())
        assertEnded(rig, dataset, collector, 1_100)
    }

    @ParameterizedTest
    @ValueSource(strings = ["stop", "interrupt"])
    fun `a request while the old session drains reaches the waiting deliveries`(call: String) {
        val rig = rig("drain-$call")
        val dataset = rig.create()
        val real = DurableEvidenceWriter(dataset, iexConfig, rig.admission)
        var collector: DurableCollector? = null
        var asked: DurableStop? = null
        collector = DurableCollector(dataset, iexConfig, rig.admission, DurableCollectorLimits(rotateAtReceipts = 2),
            object : BatchEvidenceWriter by real {
                override fun inspect(text: String, receivedAt: MarketTimestamp,
                    availableAt: MarketTimestamp): FrameInspection {
                    // The third delivery waits in the session that is due to be continued.
                    if (asked == null && receivedAt == stamp(1_260)) asked = collector!!.ask(call, 1_260)
                    return real.inspect(text, receivedAt, availableAt)
                }
            })
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        collector.store(rig, candle(18), 1_200)
        collector.deliver(rig, candle(19), 1_260)
        val batch = collector.processBatch(stamp(1_260))
        assertTrue(checkNotNull(asked).busy)
        assertTrue(batch.ended, "$batch")
        assertEquals(if (call == "stop") 3L else 2L, rig.count("raw_receipts"),
            "a stop writes what was queued and an interruption does not")
        assertEquals(listOf("S1"), rig.sessions())
        val record = dataset.records()!!.single()
        assertEquals(if (call == "stop") SessionEventKind.STOPPED else SessionEventKind.FAILED, record.ended)
        assertEquals(if (call == "stop") 0L else 1L, record.diagnostics!!.discardedFrames)
        assertEquals(3L, record.diagnostics!!.offered)
        assertEnded(rig, dataset, collector, 1_320)
    }

    @ParameterizedTest
    @ValueSource(strings = ["old-batch-fails", "continuation-not-announced"])
    fun `a session that fails while being continued ends the collection`(case: String) {
        val rig = rig(case)
        var armed = false
        val faults = object : com.vela.android.lab.core.marketdataset.integrity.TrustedReferenceStore by rig.references {
            override fun replace(expected: com.vela.android.lab.core.marketdataset.integrity.TrustedReference,
                next: com.vela.android.lab.core.marketdataset.integrity.TrustedReference):
                com.vela.android.lab.core.marketdataset.integrity.ReferenceWrite {
                val kind = next.pending?.kind
                val refuse = armed && kind == if (case == "old-batch-fails")
                    com.vela.android.lab.core.marketdataset.integrity.OperationKind.EVIDENCE
                else com.vela.android.lab.core.marketdataset.integrity.OperationKind.SESSION_START
                return if (refuse) {
                    armed = false
                    com.vela.android.lab.core.marketdataset.integrity.ReferenceWrite.NOT_WRITTEN
                } else rig.references.replace(expected, next)
            }
        }
        val dataset = rig.create(store = faults)
        val collector = rig.collector(dataset, DurableCollectorLimits(rotateAtReceipts = 2))
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        collector.store(rig, candle(18), 1_200)
        collector.deliver(rig, candle(19), 1_260)
        armed = true
        val batch = collector.processBatch(stamp(1_260))
        assertTrue(batch.ended, "$batch")
        assertEquals(listOf("S1"), rig.sessions(), "no fresh session may hide the failure")
        assertEquals(listOf("S1:FAILED"), rig.endings())
        assertEnded(rig, dataset, collector, 1_320)
    }
}
