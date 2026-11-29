package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.*
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Seeded check of the B1 invariants against an independent ledger of what happened to every delivery, with clocks that
 * jump forward and back, far future claims, overflow, discards and connection events. Storage-free writer.
 */
class QualityClockRandomizedTest {
    private class Delivery(val earliest: Long, var refused: Boolean? = null)
    private class Captured(val boundary: ObservationBoundary, val cutoff: Long, val historical: DatasetQualityReport,
        val current: DatasetQualityReport)

    @Test fun `no clock anomaly ever hides refused input or rewrites a captured report`() {
        var refusals = 0; var historical = 0; var unavailable = 0; var exact = 0; var captured = 0; var healthy = 0
        for (seed in 0 until 300) {
            val random = Random(seed)
            val writer = FakeEvidenceWriter()
            val session = OfflineMarketCollector(writer, CollectorLimits(maxQueuedFrames = 3)).active()
            val ledger = mutableListOf<Delivery>()
            val queued = ArrayDeque<Delivery>()
            val snapshots = mutableListOf<Captured>()
            var clock = 100L
            // A third of the sessions have a healthy clock, so the healthy outcomes are exercised too.
            val anomalies = seed % 3 != 0
            repeat(5 + random.nextInt(30)) { step ->
                clock += random.nextLong(1, 20)
                val context = "seed=$seed step=$step"
                val choice = random.nextInt(10)
                when (if (!anomalies && choice == 1) 0 else choice) {
                    0 -> session.processNext()?.let { queued.removeFirst().refused = it.disposition == CollectorFrameDisposition.REJECTED }
                    1 -> { session.connectionLost(stamp(clock)); if (random.nextBoolean()) session.recover(stamp(clock)) }
                    else -> {
                        val jump = if (!anomalies) 0L else when (random.nextInt(10)) {
                            0 -> random.nextLong(100, 900)
                            1 -> -random.nextLong(1, 90)
                            2 -> 4_000_000_000L
                            else -> 0L
                        }
                        val available = maxOf(0L, clock + jump)
                        val received = if (anomalies && random.nextInt(4) == 0) maxOf(0L, clock - random.nextLong(0, 30))
                            else available
                        val text = if (anomalies) listOf("market", "market", "market", "control", "error", "garbage")[random.nextInt(6)]
                            else "market"
                        writer.rejection = if (anomalies && random.nextInt(8) == 0) EvidenceRejection.UNRESOLVED_PARENT else null
                        val delivery = Delivery(minOf(received, available))
                        ledger += delivery
                        val offer = session.offer(input(text, received, available))
                        if (offer.status != CollectorOfferStatus.QUEUED) delivery.refused = true else {
                            queued += delivery
                            if (!anomalies || random.nextInt(3) != 0) {
                                while (queued.isNotEmpty()) {
                                    val result = session.processNext()!!
                                    queued.removeFirst().refused = result.disposition == CollectorFrameDisposition.REJECTED
                                }
                            }
                        }
                    }
                }
                if (random.nextInt(4) == 0) {
                    val boundary = session.observationBoundary()
                    val cutoff = random.nextLong(0, clock + 200)
                    snapshots += Captured(boundary, cutoff, session.qualityReport(stamp(cutoff), boundary),
                        session.currentQualityReport(boundary))
                }
                // The current report counts every refusal exactly.
                val counters = session.snapshot().counters
                val refused = counters.rejectedFrames + counters.overflowFrames + counters.discardedFrames +
                    counters.outsideCollectionFrames
                val current = session.currentQualityReport()
                assertEquals(refused, current.observed!!.rejectedFrames, context)
                if (refused > 0) {
                    assertEquals(DatasetQualityStatus.DEGRADED, current.status, context)
                }
                // A historical report never leaves out a refusal declared at or before its cutoff.
                for (cutoff in listOf(clock, random.nextLong(0, clock + 1_000), 5_000_000_000L)) {
                    historical++
                    val report = session.qualityReport(stamp(cutoff))
                    val owed = ledger.count { it.refused == true && it.earliest <= cutoff }.toLong()
                    if (report.observed == null) {
                        unavailable++
                        assertEquals(DatasetQualityStatus.DEGRADED, report.status, context)
                        assertNull(report.persisted, context)
                    } else {
                        exact++
                        assertTrue(report.observed!!.rejectedFrames >= owed, "$context cutoff=$cutoff owed=$owed $report")
                    }
                    if (owed > 0) {
                        assertNotEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, report.status, "$context $report")
                        assertNotEquals(DatasetQualityStatus.NO_DATA, report.status, "$context $report")
                    }
                }
            }
            session.processNext()?.let { queued.removeFirst().refused = it.disposition == CollectorFrameDisposition.REJECTED }
            clock += 1
            if (random.nextBoolean()) session.stop(stamp(clock)) else {
                queued.forEach { it.refused = true }
                session.interrupt(stamp(clock))
            }
            if (session.currentQualityReport().status == DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE) healthy++
            for (each in snapshots) {
                assertEquals(each.historical, session.qualityReport(stamp(each.cutoff), each.boundary), "seed=$seed")
                assertEquals(each.current, session.currentQualityReport(each.boundary), "seed=$seed")
                captured++
            }
            refusals += ledger.count { it.refused == true }
        }
        println("CLOCK_RANDOM refusals=$refusals historical=$historical unavailable=$unavailable exact=$exact " +
            "captured=$captured healthySessions=$healthy")
        assertTrue(refusals > 500 && unavailable > 500 && exact > 2_000 && captured > 500 && healthy > 25,
            "refusals=$refusals unavailable=$unavailable exact=$exact captured=$captured healthy=$healthy")
    }
}
