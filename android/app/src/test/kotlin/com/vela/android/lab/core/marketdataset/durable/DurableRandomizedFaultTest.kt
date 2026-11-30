package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import java.nio.file.Path
import java.util.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.7: randomized runs with a process death at a random protocol point, repeated recovery and continuation. Seeds are
 * fixed (9000 + n). The model holds only what was acknowledged and what the crash point implies; storage must equal it.
 */
class DurableRandomizedFaultTest {
    @TempDir lateinit var temp: Path

    @Test fun `storage always equals what was acknowledged plus what reconciliation established`() {
        var crashes = 0; var recoveredCommitted = 0; var recoveredAbsent = 0; var acknowledged = 0; var runs = 0
        for (seed in 0 until 60) {
            val random = Random(9_000L + seed)
            DurableRig(temp, "fault-$seed").use { rig ->
                val expected = LinkedHashSet<IngestPosition>()
                var dataset = rig.create()
                var session = 0
                var at = 1_100L
                var minute = 17L
                var attempts = 0
                while (session < 4 && attempts < 80) {
                    val collector = rig.collector(dataset)
                    val id = collector.begin("S$session", at)
                    var alive = true
                    while (alive && attempts < 80) {
                        attempts++
                        val count = 1 + random.nextInt(4)
                        repeat(count) {
                            at += 60
                            val text = if (random.nextInt(4) == 0) quote(time = minuteText(minute)) else candle(minute++)
                            assertEquals(CollectorOfferStatus.QUEUED, collector.deliver(rig, text, at).status)
                        }
                        val point = if (random.nextInt(3) == 0) CrashPoint.values()[random.nextInt(CrashPoint.values().size)] else null
                        if (point == null) {
                            for (frame in collector.processBatch(stamp(at)).frames) {
                                assertEquals(CollectorFrameDisposition.COMMITTED, frame.disposition, "seed=$seed")
                                expected += IngestPosition(id, IngestSequence(frame.firstSequence!!))
                                acknowledged++
                            }
                            if (random.nextInt(6) == 0) { assertTrue(collector.stop(stamp(at)).recorded); alive = false }
                        } else {
                            val first = rig.rows("raw_receipts", "WHERE session_id='${id.value}'").size.toLong()
                            dataset.probe = {
                                if (it == point) {
                                    rig.references.beforePublish = { throw SimulatedCrash() }
                                    throw SimulatedCrash()
                                }
                            }
                            assertThrows(SimulatedCrash::class.java, { collector.processBatch(stamp(at)) }, "seed=$seed $point")
                            crashes++
                            rig.processDeath()
                            rig.references.beforePublish = null
                            dataset = rig.open()
                            val applied = point >= CrashPoint.AFTER_COMMIT
                            if (dataset.status().state == DurableState.UNRESOLVED_OPERATION) {
                                val report = dataset.reconcile()
                                assertEquals(if (applied) ReconciliationOutcome.CONFIRMED_COMMITTED
                                    else ReconciliationOutcome.CONFIRMED_NOT_COMMITTED, report.outcome, "seed=$seed $point")
                                assertEquals(ResolveOutcome.RESOLVED, dataset.resolve(report))
                            }
                            if (applied) {
                                repeat(count) { expected += IngestPosition(id, IngestSequence(first + it)) }
                                recoveredCommitted++
                            } else recoveredAbsent++
                            assertTrue(dataset.recoverInterruptedSessions(stamp(at)) is RecoveryOutcome.Recovered, "seed=$seed")
                            alive = false
                        }
                    }
                    if (alive) { assertTrue(collector.stop(stamp(at)).recorded) }
                    assertEquals(DurableState.READY, dataset.status().state, "seed=$seed")
                    session++
                }
                val stored = rig.rows("raw_receipts").map {
                    IngestPosition(IngestSessionId(it.getValue("session_id")!!), IngestSequence(it.getValue("sequence")!!.toLong()))
                }.toSet()
                assertEquals(expected, stored, "seed=$seed")
                assertEquals(expected.size.toLong(), dataset.status().storedReceipts)
                rig.processDeath()
                assertEquals(DurableState.READY, rig.open().status().state, "seed=$seed")
                val result = rig.repository().capture(durableRequest(cutoff = 10_000_000))
                if (expected.isNotEmpty()) assertEquals(expected, result.value().evidence.map { it.ingestPosition }.toSet())
                runs++
            }
        }
        println("V2_RANDOM_FAULTS seeds=60 crashes=$crashes committedByReconciliation=$recoveredCommitted " +
            "absentByReconciliation=$recoveredAbsent acknowledged=$acknowledged")
        assertEquals(60, runs)
        assertTrue(crashes > 60 && recoveredCommitted > 10 && recoveredAbsent > 20 && acknowledged > 200,
            "$crashes $recoveredCommitted $recoveredAbsent $acknowledged")
    }
}
