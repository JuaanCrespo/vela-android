package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import java.time.Instant
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** 3.a.7: trusted time admission with deterministic fake clocks. No real time is read anywhere. */
class ClockAdmissionTest {
    private val second = 1_000_000_000L
    private var now = 1_000L
    private var sample: TrustedTimeSample? = null
    private var follow = true
    private var elapsed = 0L
    private val source = TrustedTimeSource { if (follow) TrustedTimeSample(stamp(now), elapsed, 0) else sample }
    private val policy = ClockAdmissionPolicy(version = 3, maxDeclaredAheadNanos = 5 * second,
        maxReceiptBehindNanos = 600 * second, maxEventAheadNanos = 60 * second, maxSampleAgeNanos = 30 * second,
        maxUncertaintyNanos = 2 * second)
    private val admission = TimeAdmission(policy, source) { elapsed }

    @Test fun `no tolerance has a default and none may be unbounded`() {
        assertEquals(1, ClockAdmissionPolicy::class.java.constructors.count { !it.isSynthetic })
        assertEquals(6, ClockAdmissionPolicy::class.java.constructors.single { !it.isSynthetic }.parameterCount)
        assertTrue(ClockAdmissionPolicy::class.java.constructors.none { it.isSynthetic }, "no default arguments")
        for (build in listOf<() -> ClockAdmissionPolicy>({ policy.copy(version = 0) },
            { policy.copy(maxDeclaredAheadNanos = -1) }, { policy.copy(maxReceiptBehindNanos = ClockAdmissionPolicy.MAX_NANOS + 1) },
            { policy.copy(maxSampleAgeNanos = 0) }, { policy.copy(maxEventAheadNanos = -1) }, { policy.copy(maxUncertaintyNanos = -1) })) {
            assertThrows(IllegalArgumentException::class.java) { build() }
        }
    }

    @Test fun `declared times are judged against trusted time at their exact bounds`() {
        fun arrival(received: MarketTimestamp, available: MarketTimestamp = received) = admission.judgeArrival(received, available)
        assertNull(arrival(stamp(1_000)))
        assertNull(arrival(stamp(1_005)))
        assertEquals(ClockRefusal.RECEIPT_IN_FUTURE, arrival(stamp(1_005, 1)))
        assertNull(arrival(stamp(400)))
        assertEquals(ClockRefusal.RECEIPT_TOO_OLD, arrival(stamp(399, 999_999_999)))
        assertEquals(ClockRefusal.AVAILABILITY_IN_FUTURE, arrival(stamp(1_000), stamp(1_005, 1)))
        fun evidence(event: Long, received: Long = 1_000) =
            admission.judgeEvidence(stamp(received), stamp(received), listOf(stamp(event)))
        assertNull(evidence(1_060))
        assertEquals(ClockRefusal.EVENT_IN_FUTURE, evidence(1_061))
        // Older market event times are ordinary data, and a queued receipt's age is not judged again.
        assertNull(evidence(-1_000_000))
        assertNull(evidence(0, received = 1))
        assertEquals(ClockRefusal.RECEIPT_IN_FUTURE, evidence(0, received = 5_000))
        assertEquals(ClockRefusal.EVENT_IN_FUTURE,
            admission.judgeEvidence(stamp(1_000), stamp(1_000), listOf(stamp(0), stamp(Instant.MAX.epochSecond))))
    }

    @Test fun `trusted time is carried forward by elapsed time only, and goes stale`() {
        follow = false
        sample = TrustedTimeSample(stamp(1_000), 0, 0)
        elapsed = 20 * second
        assertNull(admission.judgeArrival(stamp(1_025), stamp(1_025)))
        assertEquals(ClockRefusal.RECEIPT_IN_FUTURE, admission.judgeArrival(stamp(1_025, 1), stamp(1_025, 1)))
        elapsed = 30 * second + 1
        assertEquals(ClockRefusal.TRUSTED_TIME_STALE, admission.readiness())
        assertEquals(ClockRefusal.TRUSTED_TIME_STALE, admission.judgeArrival(stamp(1_000), stamp(1_000)))
        elapsed = 5 * second
        assertEquals(ClockRefusal.ELAPSED_CLOCK_REGRESSION, admission.readiness())
        elapsed = 40 * second
        sample = TrustedTimeSample(stamp(1_040), 41 * second, 0)
        assertEquals(ClockRefusal.ELAPSED_CLOCK_REGRESSION, admission.readiness(), "a sample from the future")
    }

    @Test fun `missing, uncertain or negative uncertainty admits nothing`() {
        follow = false
        assertEquals(ClockRefusal.TRUSTED_TIME_UNAVAILABLE, admission.readiness())
        sample = TrustedTimeSample(stamp(1_000), 0, 2 * second)
        assertNull(admission.readiness())
        // Uncertainty widens the future bound, never narrows it.
        assertNull(admission.judgeArrival(stamp(1_007), stamp(1_007)))
        sample = TrustedTimeSample(stamp(1_000), 0, 2 * second + 1)
        assertEquals(ClockRefusal.TRUSTED_TIME_UNCERTAIN, admission.readiness())
        sample = TrustedTimeSample(stamp(1_000), 0, -1)
        assertEquals(ClockRefusal.TRUSTED_TIME_UNCERTAIN, admission.readiness())
    }

    @Test fun `bounds at the ends of the timestamp range saturate`() {
        follow = false
        sample = TrustedTimeSample(MarketTimestamp(Instant.MAX.epochSecond, 0), 0, 0)
        assertNull(admission.judgeArrival(MarketTimestamp(Instant.MAX.epochSecond, 0), MarketTimestamp(Instant.MAX.epochSecond, 0)))
        sample = TrustedTimeSample(MarketTimestamp(Instant.MIN.epochSecond, 0), 0, 0)
        assertNull(admission.judgeArrival(MarketTimestamp(Instant.MIN.epochSecond, 0), MarketTimestamp(Instant.MIN.epochSecond, 0)))
    }

    @Test fun `a far future receipt is refused and poisons neither the session nor later input`() {
        val writer = FakeEvidenceWriter()
        val collector = OfflineMarketCollector(writer, CollectorLimits(), admission)
        val session = collector.active(at = 1_000)
        assertEquals(CollectorOfferStatus.CLOCK_NOT_ADMITTED, session.offer(input("market", 4_000_000_000)).status)
        assertEquals(CollectorOfferStatus.CLOCK_NOT_ADMITTED, session.offer(input("market", 1_000, 9_000)).status)
        assertEquals(CollectorFrameDisposition.COMMITTED, session.feed("market", 1_000).disposition)
        val report = session.currentQualityReport()
        assertEquals(0L, report.observed!!.clockRegressions)
        assertEquals(0L, report.observed!!.availabilityRegressions)
        assertEquals(1, report.issues.single { it.reason == QualityReason.RECEIPT_TIME_NOT_ADMITTED }.count.toInt())
        assertEquals(1, report.issues.single { it.reason == QualityReason.AVAILABILITY_TIME_NOT_ADMITTED }.count.toInt())
        assertEquals(1, writer.writes.size, "refused input was never offered to the writer")
        // Declared times are recorded as given: nothing is clamped or rewritten.
        val refused = session.snapshot().diagnostics.first { it.reason == QualityReason.RECEIPT_TIME_NOT_ADMITTED }
        assertEquals(stamp(4_000_000_000), refused.receivedAt)
        session.assertBalanced()
        // The same input without admission: the published offline behaviour, which records but cannot refuse it.
        val offline = OfflineMarketCollector(FakeEvidenceWriter()).active()
        assertEquals(CollectorFrameDisposition.COMMITTED, offline.feed("market", 4_000_000_000).disposition)
        assertEquals(CollectorFrameDisposition.REJECTED, offline.feed("market", 1_000).disposition, "poisoned without admission")
    }

    @Test fun `a collector with admission starts only with usable trusted time`() {
        follow = false
        val collector = OfflineMarketCollector(FakeEvidenceWriter(), CollectorLimits(), admission)
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.CLOCK_UNAVAILABLE), collector.start(request(), stamp(0)))
        sample = TrustedTimeSample(stamp(1_000), 0, 0)
        assertTrue(collector.start(request(), stamp(0)) is CollectorStart.Started)
        assertNull(collector.reconciliationBarrier)
    }

    @Test fun `a trusted time source that throws an ordinary exception is unavailable time`() {
        var fail = false
        val failing = TimeAdmission(policy, { if (fail) throw IllegalStateException("x") else TrustedTimeSample(stamp(1_000), 0, 0) }, { 0 })
        val collector = OfflineMarketCollector(FakeEvidenceWriter(), CollectorLimits(), failing)
        val session = collector.active(at = 1_000)
        fail = true
        assertEquals(CollectorOfferStatus.CLOCK_NOT_ADMITTED, session.offer(input("market", 1_000)).status)
        assertFalse(session.snapshot().processingAborted)
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.ACTIVE_SESSION), collector.start(request("S2"), stamp(0)))
        session.stop(stamp(1_001))
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.CLOCK_UNAVAILABLE), collector.start(request("S2"), stamp(0)))
    }
}
