package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.6-R1, audit finding B1: input refused after a clock anomaly must stay visible, and input that was never stored
 * must not move the committed evidence watermark. Disposable databases and fixed times; no clock is read.
 */
class QualityClockRemediationTest {
    @TempDir lateinit var temp: Path
    private val opened = mutableListOf<MarketDatasetStore>()
    /** 2100-01-01T00:00:00Z, a fixed far-future claim. */
    private val far = 4_102_444_800L

    private class Rig(val sql: JdbcMarketConnection, val collector: OfflineMarketCollector)

    private fun rig(limits: CollectorLimits = CollectorLimits()): Rig {
        val sql = JdbcMarketConnection(temp.resolve("r1-${opened.size}.db"))
        val store = MarketDatasetStore.open(sql, DatasetId("3a6-r1-clock")).also { opened += it }
        return Rig(sql, OfflineMarketCollector(StoreBackedEvidenceWriter(store, iexConfig), limits))
    }

    @AfterEach fun close() = opened.forEach { it.close() }

    /** A report that claims nothing was wrong, or exact counts without any refusal, after input was refused. */
    private fun assertNeverHealthy(report: DatasetQualityReport, refusedAtLeast: Long) {
        assertNotEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, report.status, "$report")
        assertNotEquals(DatasetQualityStatus.NO_DATA, report.status, "$report")
        report.observed?.let { assertTrue(it.rejectedFrames >= refusedAtLeast, "hidden refusals: $report") }
    }

    /** The audit reproduction: one delivery ten minutes ahead, then the clock is corrected. */
    private fun tenMinuteLead(rig: Rig = rig()): OfflineCollectorSession {
        val session = rig.collector.active()
        assertNotNull(session.feed(minuteBar(0), 60).firstSequence)
        assertNotNull(session.feed(minuteBar(1), 720).firstSequence)
        for (minute in 2L..5L) {
            assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION, session.feed(minuteBar(minute), (minute + 1) * 60).reason)
        }
        assertEquals(CollectorTransition.APPLIED, session.stop(stamp(400)).transition)
        return session
    }

    @Test fun `B1 reproduction a ten minute clock lead never hides the refused deliveries`() {
        val session = tenMinuteLead()
        assertEquals(4L, session.snapshot().counters.rejectedFrames)
        for (cutoff in listOf(180L, 360L, 400L, 719L, 720L, 10_000L)) {
            assertNeverHealthy(session.qualityReport(stamp(cutoff)), refusedAtLeast = if (cutoff >= 360) 4 else 1)
        }
    }

    @Test fun `B1 reproduction an unreadable far future frame does not poison the committed watermark`() {
        val rig = rig()
        val session = rig.collector.active()
        assertEquals(QualityReason.UNREADABLE_FRAME, session.feed("garbage", received = 3, available = far).reason)
        assertEquals(0L, session.feed(minuteBar(0), 60).firstSequence)
        session.stop(stamp(100))
        assertEquals(1L, rig.sql.count("raw_receipts"))
        assertNeverHealthy(session.qualityReport(stamp(100)), refusedAtLeast = 1)
    }

    @Test fun `B1 reproduction a far future frame offered before activation does not poison the committed watermark`() {
        val rig = rig()
        val session = rig.collector.created()
        session.offer(input(minuteBar(0), received = 1, available = far))
        assertEquals(CollectorTransition.APPLIED, session.activate(stamp(2)))
        assertEquals(0L, session.feed(minuteBar(1), 120).firstSequence)
        session.stop(stamp(130))
        assertNeverHealthy(session.qualityReport(stamp(130)), refusedAtLeast = 1)
    }

    @Test fun `B1 reproduction a committed far future frame fails closed and stays visible`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60); session.feed(minuteBar(1), 120)
        assertNotNull(session.feed(minuteBar(2), received = 180, available = far).firstSequence)
        for (minute in 3L..6L) {
            assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION, session.feed(minuteBar(minute), (minute + 1) * 60).reason)
        }
        assertEquals(CollectorTransition.APPLIED, session.stop(stamp(480)).transition)
        assertEquals(3L, rig.sql.count("raw_receipts"))
        for (cutoff in listOf(480L, 1_000_000L, far - 1, far)) assertNeverHealthy(session.qualityReport(stamp(cutoff)), 4)
    }

    @Test fun `B1 reproduction the next session reports every refusal behind the committed watermark`() {
        val collector = rig().collector
        collector.active().also { it.feed(minuteBar(0), received = 60, available = far); it.stop(stamp(310)) }
        val second = collector.active(request("S2"), at = 320)
        for (minute in 6L..8L) {
            assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION, second.feed(minuteBar(minute), (minute + 1) * 60).reason)
        }
        val report = second.qualityReport(stamp(600))
        assertNeverHealthy(report, refusedAtLeast = 3)
        assertEquals(3L, report.observed!!.rejectedFrames)
    }

    private fun DatasetQualityReport.reasons() = issues.associate { it.reason to it.count }

    private fun assertUnavailableCounts(report: DatasetQualityReport) {
        assertEquals(DatasetQualityStatus.DEGRADED, report.status, "$report")
        assertNull(report.persisted); assertNull(report.observed); assertTrue(report.coverage.isEmpty())
        assertTrue(QualityLimitation.HISTORICAL_ACCOUNTING_UNAVAILABLE in report.limitations)
        assertTrue(QualityReason.OBSERVATION_ORDER_INCONSISTENT in report.reasons(), "$report")
    }

    @Test fun `the current report accounts for every delivery of the ten minute lead`() {
        val session = tenMinuteLead()
        val current = session.currentQualityReport()
        assertNull(current.cutoff)
        assertEquals(DatasetQualityStatus.DEGRADED, current.status)
        assertEquals(4L, current.observed!!.rejectedFrames); assertEquals(4L, current.observed!!.availabilityRegressions)
        assertEquals(6L, current.observed!!.dataFrames); assertEquals(2L, current.persisted!!.receipts)
        assertEquals(mapOf(QualityReason.CLOCK_REGRESSION to 4L, QualityReason.AVAILABILITY_CLOCK_REGRESSION to 4L),
            current.reasons())
        assertEquals(session.observationBoundary().through, current.observationBoundary)
        assertEquals(stamp(400), current.endedAt)
    }

    @Test fun `historical cutoffs around the anomaly are exact incomplete or explicitly unavailable`() {
        val session = tenMinuteLead()
        // Before anything claiming a later time was needed to explain the cutoff: exact, and honestly unfinished.
        val before = session.qualityReport(stamp(100))
        assertEquals(DatasetQualityStatus.PARTIAL, before.status)
        assertEquals(1L, before.persisted!!.receipts); assertEquals(0L, before.observed!!.rejectedFrames)
        assertNull(before.endedAt)
        // Between the corrected clock and the lead: the claimed times cannot say what had happened.
        for (cutoff in listOf(180L, 400L, 719L)) assertUnavailableCounts(session.qualityReport(stamp(cutoff)))
        // After every claimed time: exact again.
        val after = session.qualityReport(stamp(720))
        assertEquals(DatasetQualityStatus.DEGRADED, after.status)
        assertEquals(4L, after.observed!!.rejectedFrames); assertEquals(2L, after.persisted!!.receipts)
        assertFalse(QualityLimitation.HISTORICAL_ACCOUNTING_UNAVAILABLE in after.limitations)
    }

    @Test fun `a cutoff before the anomaly reads the same at every later boundary`() {
        val session = rig().collector.active()
        session.feed(minuteBar(0), 60)
        val before = session.qualityReport(stamp(100))
        session.feed(minuteBar(1), 720)
        for (minute in 2L..5L) session.feed(minuteBar(minute), (minute + 1) * 60)
        session.stop(stamp(400))
        assertEquals(before.copy(observationBoundary = null),
            session.qualityReport(stamp(100)).copy(observationBoundary = null))
    }

    @Test fun `a captured boundary reproduces its reports whatever is observed afterwards`() {
        val session = rig(CollectorLimits(maxQueuedFrames = 1)).collector.active()
        session.feed(minuteBar(0), 60)
        session.offer(input(minuteBar(1), 120))
        val boundary = session.observationBoundary()
        val current = session.currentQualityReport(boundary)
        val historical = listOf(60L, 120L, 1_000L).map { session.qualityReport(stamp(it), boundary) }
        assertEquals(1L, current.observed!!.pendingFrames); assertEquals(DatasetQualityStatus.PARTIAL, current.status)
        // A commit, an overflow, a connection loss, a regression, a far-future claim and an interruption.
        session.processNext()
        session.offer(input(minuteBar(2), 180)); session.offer(input(minuteBar(3), 240)); session.processNext()
        session.connectionLost(stamp(250)); session.recover(stamp(260))
        session.feed(minuteBar(4), 130)
        session.feed("garbage", received = 10, available = far)
        session.offer(input(minuteBar(5), 400)); session.interrupt(stamp(410))
        assertEquals(current, session.currentQualityReport(boundary))
        assertEquals(historical, listOf(60L, 120L, 1_000L).map { session.qualityReport(stamp(it), boundary) })
        assertNotEquals(current, session.currentQualityReport())
        assertEquals(DatasetQualityStatus.DEGRADED, session.currentQualityReport().status)
        // The same cutoff at a newer boundary is allowed to differ.
        assertNotEquals(historical[1], session.qualityReport(stamp(120)))
        assertThrows(UnsupportedOperationException::class.java) { (current.issues as MutableList).clear() }
    }

    @Test fun `an unknown observation boundary evaluates nothing`() {
        val first = rig().collector.active()
        val second = rig().collector.active()
        first.feed(minuteBar(0), 60); second.feed(minuteBar(0), 60)
        val foreign = first.observationBoundary()
        for (report in listOf(second.currentQualityReport(foreign), second.qualityReport(stamp(100), foreign))) {
            assertEquals(DatasetQualityStatus.UNKNOWN, report.status)
            assertNull(report.persisted); assertNull(report.observed); assertNull(report.observationBoundary)
            assertTrue(report.issues.isEmpty()); assertTrue(report.coverage.isEmpty())
            assertTrue(QualityLimitation.UNKNOWN_OBSERVATION_BOUNDARY in report.limitations)
        }
    }

    @Test fun `an unreadable far future frame is counted at every cutoff reaching its receipt`() {
        val session = rig().collector.active()
        session.feed("garbage", received = 3, available = far)
        val alone = session.qualityReport(stamp(100))
        assertUnavailableCounts(alone)
        assertTrue(QualityReason.UNREADABLE_FRAME in alone.reasons())
        assertEquals(1L, session.currentQualityReport().observed!!.rejectedFrames)
        assertEquals(DatasetQualityStatus.DEGRADED, session.currentQualityReport().status)
        // Nothing was declared at or before this cutoff: the session did not exist for that input yet.
        assertEquals(0L, session.qualityReport(stamp(2)).observed!!.rejectedFrames)
    }

    @Test fun `a valid far future commit is a stated fail closed limitation visible in every current report`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        assertEquals(CollectorFrameDisposition.COMMITTED, session.feed(minuteBar(1), received = 120, available = far).disposition)
        // Detected as soon as anything claims an earlier time, even without a refusal.
        assertEquals(CollectorTransition.APPLIED, session.stop(stamp(200)).transition)
        val current = session.currentQualityReport()
        assertEquals(DatasetQualityStatus.DEGRADED, current.status)
        assertEquals(mapOf(QualityReason.OBSERVATION_ORDER_INCONSISTENT to 1L), current.reasons())
        assertEquals(2L, current.persisted!!.receipts)
        assertUnavailableCounts(session.qualityReport(stamp(200)))
        assertTrue(QualityLimitation.TIME_CLAIMS_NOT_VERIFIED in current.limitations)
        assertEquals(listOf(far.toString()), rig.sql.query("SELECT available_sec FROM raw_receipts WHERE sequence=1")
            .map { it["available_sec"] }, "persisted timestamps are never rewritten")
    }

    @Test fun `refused input never moves the committed watermark so collection recovers`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        // Readable but refused by the writer, claiming a far future availability.
        assertEquals(QualityReason.UNRESOLVED_PARENT,
            session.feed(minuteBar(9, type = "u"), received = 70, available = far).reason)
        assertEquals(QualityReason.UNRESOLVED_PARENT, session.feed(minuteBar(8, type = "u"), 500).reason)
        assertEquals(1L, session.feed(minuteBar(1), 120).firstSequence)
        assertEquals(stamp(120), session.committedAvailability)
        assertEquals(CollectorState.DEGRADED, session.state)
        assertEquals(CollectorTransition.APPLIED, session.recover(stamp(130)))
        assertEquals(2L, session.feed(minuteBar(2), 180).firstSequence)
        val current = session.currentQualityReport()
        assertEquals(DatasetQualityStatus.DEGRADED, current.status)
        assertEquals(2L, current.observed!!.rejectedFrames); assertEquals(3L, current.persisted!!.receipts)
    }

    @Test fun `repeated refusals are each counted and the session stays stoppable`() {
        val session = rig().collector.active()
        session.feed(minuteBar(0), 600)
        repeat(25) { assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION, session.feed(minuteBar(1), 100L + it).reason) }
        assertEquals(CollectorState.DEGRADED, session.state)
        assertEquals(CollectorTransition.APPLIED, session.stop(stamp(200)).transition)
        assertEquals(CollectorState.STOPPED, session.state); assertNull(session.processNext())
        val current = session.currentQualityReport()
        assertEquals(25L, current.observed!!.rejectedFrames); assertEquals(25L, current.observed!!.availabilityRegressions)
        assertEquals(1L, current.persisted!!.receipts)
        assertNeverHealthy(session.qualityReport(stamp(200)), 25)
    }

    @Test fun `diagnostics keep the declared times of refused input`() {
        val session = rig().collector.active()
        session.feed(minuteBar(0), 720)
        session.feed(minuteBar(1), received = 170, available = 180)
        val diagnostic = session.snapshot().diagnostics.first { it.reason == QualityReason.AVAILABILITY_CLOCK_REGRESSION }
        assertEquals(stamp(170) to stamp(180), diagnostic.receivedAt to diagnostic.availableAt)
        assertEquals(stamp(180), diagnostic.at, "never the watermark of earlier evidence")
    }

    @Test fun `input queued behind a commit is refused when decided and was merely pending before`() {
        val session = rig().collector.active()
        session.offer(input(minuteBar(1), 200)); session.offer(input(minuteBar(0), 90))
        val queued = session.observationBoundary()
        val pending = session.currentQualityReport(queued)
        assertEquals(2L, pending.observed!!.pendingFrames); assertEquals(0L, pending.observed!!.availabilityRegressions)
        assertEquals(listOf(null, QualityReason.AVAILABILITY_CLOCK_REGRESSION), session.drain().map { it.reason })
        assertEquals(pending, session.currentQualityReport(queued))
        val decided = session.currentQualityReport()
        assertEquals(1L, decided.observed!!.rejectedFrames); assertEquals(1L, decided.observed!!.availabilityRegressions)
        assertEquals(DatasetQualityStatus.DEGRADED, decided.status)
    }

    @Test fun `callbacks on an obsolete session change only its own record`() {
        val collector = rig().collector
        val old = collector.active().also { it.feed(minuteBar(0), 60); it.stop(stamp(70)) }
        val stopped = old.observationBoundary()
        val atStop = old.currentQualityReport(stopped)
        val current = collector.active(request("S2"), at = 80)
        assertEquals(CollectorOfferStatus.NOT_COLLECTING, old.offer(input(minuteBar(1), received = 90, available = far)).status)
        assertNull(old.processNext()); assertTrue(old.drain().isEmpty())
        old.connectionLost(stamp(95)); old.interrupt(stamp(96))
        assertEquals(1L, current.feed(minuteBar(1), 120).receipts.toLong())
        current.stop(stamp(130))
        assertEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, current.currentQualityReport().status)
        assertEquals(atStop, old.currentQualityReport(stopped))
        val late = old.currentQualityReport()
        assertEquals(DatasetQualityStatus.DEGRADED, late.status); assertEquals(1L, late.observed!!.rejectedFrames)
        // The late far future claim on the old session never reached the watermark of the next one.
        assertEquals(0L, collector.active(request("S3"), at = 140).feed(minuteBar(2), 180).firstSequence)
    }

    @Test fun `overflow discards and provider errors behind a far future commit stay counted`() {
        val session = rig(CollectorLimits(maxQueuedFrames = 1)).collector.active()
        session.feed(minuteBar(0), 60)
        session.feed(minuteBar(1), received = 120, available = far)
        session.feed("""{"T":"error","code":406,"msg":"limit"}""", 150)
        session.offer(input(minuteBar(2), 180)); session.offer(input(minuteBar(3), 240))
        session.interrupt(stamp(250))
        val current = session.currentQualityReport()
        assertEquals(3L, current.observed!!.rejectedFrames, "regressed error frame, overflow and discard")
        assertEquals(1L, current.observed!!.overflowFrames); assertEquals(1L, current.observed!!.providerErrors)
        assertNeverHealthy(session.qualityReport(stamp(250)), 3)
    }

    @Test fun `refused input lost to a full log is unknown from the earliest time it declared`() {
        val session = rig(CollectorLimits(maxRecordedEvents = 1)).collector.active()
        session.feed(minuteBar(0), 60)
        assertEquals(CollectorOfferStatus.SESSION_CAPACITY,
            session.offer(input(minuteBar(1), received = 70, available = far)).status)
        val report = session.qualityReport(stamp(100))
        assertNull(report.observed); assertEquals(DatasetQualityStatus.DEGRADED, report.status)
        assertTrue(QualityLimitation.OBSERVATION_LOG_TRUNCATED in report.limitations)
    }

    @Test fun `a provider error is listed with its delivery even when that delivery claims a far future availability`() {
        val session = rig().collector.active()
        session.feed("""{"T":"error","code":406,"msg":"limit"}""", received = 5, available = far)
        val report = session.qualityReport(stamp(100))
        assertUnavailableCounts(report)
        assertTrue(QualityReason.PROVIDER_ERROR in report.reasons(), "$report")
    }

    @Test fun `ordinary availability lag on accepted or pending input never degrades a healthy session`() {
        val session = rig().collector.active()
        session.feed("""{"T":"subscription"}""", received = 10, available = 15)
        session.feed(minuteBar(0), received = 60, available = 70)
        session.offer(input(minuteBar(1), received = 120, available = 135))
        val pending = session.qualityReport(stamp(125))
        session.processNext()
        assertEquals(CollectorTransition.APPLIED, session.stop(stamp(150)).transition)
        for (cutoff in 0L..200L) {
            val report = session.qualityReport(stamp(cutoff))
            assertTrue(report.issues.isEmpty(), "at $cutoff: ${report.issues}")
            assertNotEquals(DatasetQualityStatus.DEGRADED, report.status, "at $cutoff")
        }
        assertEquals(DatasetQualityStatus.PARTIAL, pending.status)
        assertEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, session.currentQualityReport().status)
    }

    @Test fun `an unconfirmed write moves neither watermark and its report stays unknown`() {
        val writer = FakeEvidenceWriter()
        val collector = OfflineMarketCollector(writer)
        val session = collector.active()
        session.feed("market", 60)
        writer.rejection = EvidenceRejection.PERSISTENCE_UNCONFIRMED
        session.feed("market", 500)
        assertEquals(CollectorState.FAILED, session.state); assertEquals(stamp(60), session.committedAvailability)
        assertEquals(DatasetQualityStatus.UNKNOWN, session.currentQualityReport().status)
        writer.rejection = null
        // 3.a.6-R2: the unmoved watermark authorizes nothing. This writer does not block itself, so the refusal here
        // is the collector's own barrier, whatever time a later delivery would claim.
        for (at in listOf(120L, 510L, 10_000L)) {
            assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
                collector.start(request("S2"), stamp(at)))
        }
        assertEquals(1, collector.sessions.size); assertEquals(2, writer.writes.size)
    }

    @Test fun `a truncated log keeps captured counts and makes later ones unknown`() {
        val session = rig(CollectorLimits(maxRecordedEvents = 2)).collector.active()
        session.feed(minuteBar(0), 60)
        val boundary = session.observationBoundary()
        val captured = session.currentQualityReport(boundary)
        session.feed(minuteBar(1), 120)
        assertEquals(CollectorOfferStatus.SESSION_CAPACITY, session.offer(input(minuteBar(2), 30)).status)
        assertEquals(captured, session.currentQualityReport(boundary)); assertNotNull(captured.observed)
        val current = session.currentQualityReport()
        assertNull(current.observed); assertTrue(QualityLimitation.OBSERVATION_LOG_TRUNCATED in current.limitations)
        assertEquals(DatasetQualityStatus.DEGRADED, current.status)
    }
}
