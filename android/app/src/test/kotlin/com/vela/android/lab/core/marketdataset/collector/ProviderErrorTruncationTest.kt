package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.ingestion.stamp
import com.vela.android.lab.core.marketdataset.quality.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** 3.a.6-R2, audit finding N3: a provider error that does not fit the bounded log is never read as no problem. */
class ProviderErrorTruncationTest {
    /** Times the error claims: the earlier one it declared and the later one. */
    private val early = 100L
    private val late = 500L

    private fun assertNotHidden(report: DatasetQualityReport, context: String = "") {
        assertNotEquals(DatasetQualityStatus.NO_DATA, report.status, "$context $report")
        assertNotEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, report.status, "$context $report")
        val observed = report.observed
        if (observed != null) assertTrue(observed.providerErrors >= 1, "$context an exact count without the error: $report")
        else assertTrue(QualityLimitation.OBSERVATION_LOG_TRUNCATED in report.limitations ||
            QualityLimitation.HISTORICAL_ACCOUNTING_UNAVAILABLE in report.limitations, "$context $report")
    }

    private fun assertTruncationDeclared(report: DatasetQualityReport, context: String) {
        assertTrue(QualityLimitation.OBSERVATION_LOG_TRUNCATED in report.limitations, "$context $report")
        assertNull(report.observed, "$context exact counts over a truncated log")
        assertEquals(DatasetQualityStatus.DEGRADED, report.status, context)
        assertTrue(report.issues.any { it.reason == QualityReason.SESSION_CAPACITY }, "$context ${report.issues}")
    }

    private fun session(limit: Int) = OfflineMarketCollector(FakeEvidenceWriter(), CollectorLimits(maxRecordedEvents = limit)).active()

    /** [preceding] accepted frames, then one provider error declaring the two times in either order. */
    private fun errorAfter(limit: Int, preceding: Int, receivedFirst: Boolean): OfflineCollectorSession {
        val session = session(limit)
        repeat(preceding) { session.feed("control", 10L + it) }
        session.offer(input("error", received = if (receivedFirst) early else late,
            available = if (receivedFirst) late else early))
        session.processNext()
        return session
    }

    @Test fun `N3 reproduction a dropped provider error is not hidden at the earlier time it declared`() {
        val session = OfflineMarketCollector(FakeEvidenceWriter(), CollectorLimits(maxRecordedEvents = 1)).active()
        session.offer(input("error", received = 10, available = 500))
        session.processNext()
        assertEquals(1L, session.snapshot().counters.unrecordedEvents)
        for (cutoff in listOf(10L, 100L, 499L, 500L, 900L)) assertNotHidden(session.qualityReport(stamp(cutoff)))
        assertNotHidden(session.currentQualityReport())
    }

    @Test fun `N3 one below, at and above the log limit an error is counted or declared lost from its earlier time`() {
        for (preceding in listOf(0, 1, 5)) for (receivedFirst in listOf(true, false)) {
            // The preceding frames, the error frame and its signal need preceding + 2 places.
            val exact = preceding + 2
            for (limit in listOf(exact - 1, exact, exact + 1)) {
                val context = "preceding=$preceding limit=$limit receivedFirst=$receivedFirst"
                val session = errorAfter(limit, preceding, receivedFirst)
                val dropped = limit < exact
                assertEquals(if (dropped) 1L else 0L, session.snapshot().counters.unrecordedEvents, context)
                assertEquals(1L, session.snapshot().counters.providerErrors, context)
                for (cutoff in listOf(early, early + 1, late - 1, late, late + 400)) {
                    val report = session.qualityReport(stamp(cutoff))
                    assertNotHidden(report, "$context cutoff=$cutoff")
                    if (dropped) assertTruncationDeclared(report, "$context cutoff=$cutoff")
                    else assertFalse(QualityLimitation.OBSERVATION_LOG_TRUNCATED in report.limitations, "$context $cutoff")
                }
                // Before anything the error declared, nothing about it is claimed.
                val before = session.qualityReport(stamp(early - 1))
                assertFalse(QualityLimitation.OBSERVATION_LOG_TRUNCATED in before.limitations, context)
                assertEquals(0L, before.observed!!.providerErrors, context)
                val current = session.currentQualityReport()
                assertNotHidden(current, "$context current")
                if (dropped) assertTruncationDeclared(current, "$context current")
                else assertEquals(1L, current.observed!!.providerErrors, context)
            }
        }
    }

    @Test fun `N3 an error offered after the log is full keeps the report truncated from its earlier time`() {
        val session = session(2)
        session.feed("control", 10); session.feed("control", 20)
        for (attempt in listOf(late to early + 200, late to early, late + 100 to late + 50)) {
            assertEquals(CollectorOfferStatus.SESSION_CAPACITY,
                session.offer(input("error", received = attempt.first, available = attempt.second)).status)
        }
        // Refused unread: it is not counted as a provider error, so the report may not count anything exactly.
        assertNull(session.processNext())
        assertEquals(3L, session.snapshot().counters.unrecordedEvents)
        // The earliest claim among everything lost decides, not the first one lost.
        for (cutoff in listOf(early, early + 199, late, 10_000L)) {
            assertTruncationDeclared(session.qualityReport(stamp(cutoff)), "cutoff=$cutoff")
        }
        assertFalse(QualityLimitation.OBSERVATION_LOG_TRUNCATED in session.qualityReport(stamp(early - 1)).limitations)
        assertTruncationDeclared(session.currentQualityReport(), "current")
    }

    @Test fun `N3 a connection interruption lost to a full log stays visible beside a provider error`() {
        val session = session(2)
        session.feed("control", 10)
        session.offer(input("error", received = early, available = late))
        session.processNext()
        session.connectionLost(stamp(early + 1))
        session.recover(stamp(early + 2))
        assertEquals(1L, session.snapshot().counters.connectionInterruptions)
        for (cutoff in listOf(early, early + 2, late)) {
            assertTruncationDeclared(session.qualityReport(stamp(cutoff)), "cutoff=$cutoff")
        }
        assertTruncationDeclared(session.currentQualityReport(), "current")
    }

    @Test fun `N3 a captured boundary reproduces the report from before and after the truncation`() {
        val session = session(3)
        session.feed("control", 10)
        val untouched = session.observationBoundary()
        val earlier = session.qualityReport(stamp(late), untouched)
        val earlierCurrent = session.currentQualityReport(untouched)
        session.offer(input("error", received = early, available = late)); session.processNext()
        val recorded = session.observationBoundary()
        val kept = session.qualityReport(stamp(early), recorded)
        val keptCurrent = session.currentQualityReport(recorded)
        session.offer(input("error", received = early, available = late))
        val truncated = session.observationBoundary()
        val lost = session.qualityReport(stamp(early), truncated)
        session.offer(input("control", late + 10))
        assertEquals(earlier, session.qualityReport(stamp(late), untouched))
        assertEquals(earlierCurrent, session.currentQualityReport(untouched))
        assertEquals(kept, session.qualityReport(stamp(early), recorded))
        assertEquals(keptCurrent, session.currentQualityReport(recorded))
        assertEquals(lost, session.qualityReport(stamp(early), truncated))
        assertFalse(QualityLimitation.OBSERVATION_LOG_TRUNCATED in keptCurrent.limitations)
        assertEquals(1L, keptCurrent.observed!!.providerErrors)
        assertTruncationDeclared(lost, "captured")
    }

    @Test fun `N3 the log stays bounded however many errors arrive`() {
        val session = session(4)
        repeat(1_000) { session.offer(input("error", received = early, available = late)); session.processNext() }
        val snapshot = session.snapshot()
        // Two errors fit; the rest are refused unread and only counted.
        assertEquals(2L, snapshot.counters.providerErrors)
        assertEquals(998L, snapshot.counters.unrecordedEvents)
        assertTrue(snapshot.diagnostics.size <= 4 && snapshot.events.size <= 4, "${snapshot.diagnostics.size} ${snapshot.events.size}")
        assertTruncationDeclared(session.qualityReport(stamp(early)), "saturated")
    }
}
