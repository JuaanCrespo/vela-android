package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.IngestSessionId
import com.vela.android.lab.core.marketdataset.ingestion.stamp
import com.vela.android.lab.core.marketdataset.readiness.CollectionPhase
import com.vela.android.lab.ui.dashboard.VelaCollectionReadinessPresentation
import com.vela.android.lab.core.marketdataset.integrity.*
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * 3.a.7-R1, B9, N20 and N21: what is known about the connection belongs to the whole collection, reporting it never
 * writes on the caller's thread, and the card never calls a running collection stopped. Every frame is a synthetic
 * fixture and every wait is bounded.
 */
class CollectorConnectionRegressionTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun DurableRig.kinds(session: String) =
        rows("session_events", "WHERE session_id='$session' ORDER BY event_number").map { it["kind"] }

    @ParameterizedTest
    @ValueSource(strings = ["stays-down", "recovers"])
    fun `a lost connection stays lost in the continuing session`(case: String) {
        val rig = rig(case)
        val dataset = rig.create()
        val collector = rig.collector(dataset, DurableCollectorLimits(rotateAtReceipts = 2))
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        collector.store(rig, candle(18), 1_200)
        assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_210)))
        collector.deliver(rig, candle(19), 1_220)
        assertEquals(IngestSessionId("S1"), collector.processBatch(stamp(1_220)).rotatedFrom)
        assertEquals(IngestSessionId("S1~1"), collector.currentSession)
        if (case == "recovers") {
            assertEquals(CollectorTransition.APPLIED, collector.connectionRecovered(stamp(1_900)))
            collector.store(rig, candle(31), 1_920)
        }
        assertTrue(collector.stop(stamp(1_960)).recorded)
        val last = dataset.records()!!.single { it.session == IngestSessionId("S1~1") }
        assertEquals(DurableSessionQuality.PROBLEMS_RECORDED, last.quality, "the session that was disconnected")
        assertTrue("CONNECTION_LOST" in rig.kinds("S1~1"), "${rig.kinds("S1~1")}")
        assertEquals(case == "recovers", "CONNECTION_RECOVERED" in rig.kinds("S1~1"))
        // The one interruption is counted once, in the session where it happened.
        assertEquals(1L, dataset.records()!!.sumOf { it.diagnostics!!.connectionInterruptions })
    }

    @Test fun `reporting a connection change writes nothing on the caller's thread and loses nothing`() {
        val rig = rig("caller-thread")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        // Storage is held by another connection, so a durable write would have to wait for it.
        val holder = com.vela.android.lab.core.marketdataset.storage.JdbcMarketConnection(rig.storage.file)
        holder.execute("BEGIN EXCLUSIVE")
        var answer: CollectorTransition? = null
        val started = System.nanoTime()
        val transport = thread(isDaemon = true) { answer = collector.connectionLost(stamp(1_110)) }
        transport.join(20_000)
        val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        holder.execute("ROLLBACK")
        holder.close()
        assertFalse(transport.isAlive)
        assertEquals(CollectorTransition.APPLIED, answer)
        assertTrue(waited < 2_000, "the transport thread waited $waited ms")
        assertEquals(listOf("STARTED", "ACTIVATED"), rig.kinds("S1"))
        // The next consumer call records it, in order.
        collector.processBatch(stamp(1_120))
        assertEquals(listOf("STARTED", "ACTIVATED", "CONNECTION_LOST"), rig.kinds("S1").filter { it != "CHECKPOINT" })
    }

    @Test fun `a connection record that cannot be written is kept for the next call`() {
        val rig = rig("journal-refused")
        var armed = false
        val faults = object : TrustedReferenceStore by rig.references {
            override fun replace(expected: TrustedReference, next: TrustedReference): ReferenceWrite =
                if (armed && next.pending?.kind == OperationKind.SESSION_EVENT) {
                    armed = false; ReferenceWrite.NOT_WRITTEN
                } else rig.references.replace(expected, next)
        }
        val dataset = rig.create(store = faults)
        val collector = rig.collector(dataset)
        collector.begin("S1")
        armed = true
        assertEquals(CollectorTransition.APPLIED, collector.connectionLost(stamp(1_110)))
        collector.processBatch(stamp(1_120))
        collector.processBatch(stamp(1_130))
        assertTrue("CONNECTION_LOST" in rig.kinds("S1"), "${rig.kinds("S1")}")
        assertTrue(collector.stop(stamp(1_140)).recorded)
        assertEquals(1L, rig.kinds("S1").count { it == "CONNECTION_LOST" }.toLong())
    }

    @Test fun `a running collection that needs review is never shown as stopped`() {
        val rig = rig("card")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        assertTrue(dataset.requireReview(ReviewReason.PROCESSING_ABORTED, null))
        val snapshot = collector.readiness(runtimeApproved = true, simulated = true)
        assertEquals(CollectionPhase.REVIEW_REQUIRED, snapshot.phase)
        assertTrue(snapshot.canStop, "the collection is running")
        val card = VelaCollectionReadinessPresentation.model(snapshot, startConnected = true, stopConnected = true)
        assertTrue(card.stopEnabled, "${card.stopUnavailableReason}")
        assertNull(card.stopUnavailableReason)
        assertFalse(card.startEnabled)
    }
}
