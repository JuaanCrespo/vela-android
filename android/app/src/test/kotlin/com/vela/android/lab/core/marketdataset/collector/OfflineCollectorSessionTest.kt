package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/** Lifecycle, ownership and capacity rules with a storage-free writer double. */
class OfflineCollectorSessionTest {
    private val writer = FakeEvidenceWriter()
    private val collector = OfflineMarketCollector(writer)
    private val applied = CollectorTransition.APPLIED
    private val invalid = CollectorTransition.REJECTED_INVALID_STATE

    @Test fun `complete lifecycle moves through every state explicitly`() {
        assertEquals(CollectorState.IDLE, collector.state); assertTrue(collector.sessions.isEmpty())
        val session = collector.created(at = 10)
        assertEquals(CollectorState.STARTING, session.state)
        assertEquals(applied, session.activate(stamp(11))); assertEquals(CollectorState.COLLECTING, session.state)
        assertEquals(0L, session.feed("market:2", 60).firstSequence)
        assertEquals(applied, session.connectionLost(stamp(70))); assertEquals(CollectorState.DEGRADED, session.state)
        assertEquals(applied, session.recover(stamp(80))); assertEquals(CollectorState.COLLECTING, session.state)
        assertEquals(applied, session.requestStop(stamp(90))); assertEquals(CollectorState.STOPPING, session.state)
        assertEquals(CollectorOfferStatus.NOT_COLLECTING, session.offer(input("market", 91)).status)
        assertEquals(applied, session.completeStop(stamp(100))); assertEquals(CollectorState.STOPPED, collector.state)
        val snapshot = session.snapshot()
        assertEquals(stamp(10), snapshot.startedAt); assertEquals(stamp(11), snapshot.activatedAt)
        assertEquals(stamp(100), snapshot.endedAt); assertNull(snapshot.failure)
        assertEquals(1L, snapshot.counters.connectionInterruptions); assertEquals(2L, snapshot.counters.acceptedReceipts)
        assertEquals(listOf(QualityReason.INPUT_AFTER_STOP), snapshot.diagnostics.map { it.reason })
        assertEquals(listOf(ObservedSignal(stamp(70), ObservedSignalKind.CONNECTION_LOST),
            ObservedSignal(stamp(80), ObservedSignalKind.CONNECTION_RECOVERED)), snapshot.events)
        session.assertBalanced()
    }

    @Test fun `invalid transitions are rejected explicitly and change nothing`() {
        val session = collector.created()
        for (action in listOf<() -> CollectorTransition>({ session.recover(stamp(1)) }, { session.connectionLost(stamp(1)) },
            { session.completeStop(stamp(1)) })) assertEquals(invalid, action())
        assertNull(session.processNext()); assertTrue(session.drain().isEmpty())
        assertEquals(CollectorOfferStatus.NOT_COLLECTING, session.offer(input("market", 1)).status)
        assertEquals(QualityReason.INPUT_BEFORE_ACTIVATION, session.snapshot().diagnostics.single().reason)
        assertTrue(writer.writes.isEmpty())
        assertEquals(applied, session.activate(stamp(2)))
        assertEquals(invalid, session.activate(stamp(3))); assertEquals(invalid, session.recover(stamp(3)))
        assertEquals(invalid, session.completeStop(stamp(3))); assertEquals(CollectorState.COLLECTING, session.state)
        assertEquals(stamp(2), session.snapshot().activatedAt)
    }

    @Test fun `repeated stop and every late transition leave a stopped session untouched`() {
        val session = collector.active()
        session.feed("market", 60)
        assertEquals(applied, session.stop(stamp(70)).transition)
        val stopped = session.snapshot()
        assertEquals(CollectorStop(invalid, emptyList()), session.stop(stamp(80)))
        for (action in listOf(session::activate, session::recover, session::connectionLost, session::requestStop,
            session::completeStop, session::fail, session::interrupt)) assertEquals(invalid, action(stamp(90)))
        assertEquals(stopped, session.snapshot())
    }

    @Test fun `late event after stop is counted and never written`() {
        val session = collector.active()
        session.stop(stamp(70))
        assertEquals(CollectorOfferStatus.NOT_COLLECTING, session.offer(input("market", 80)).status)
        assertNull(session.processNext()); assertTrue(writer.writes.isEmpty())
        assertEquals(1L, session.snapshot().counters.outsideCollectionFrames)
        assertEquals(CollectorState.STOPPED, session.state)
        assertEquals(DatasetQualityStatus.DEGRADED, session.qualityReport(stamp(80)).status)
        assertEquals(DatasetQualityStatus.NO_DATA, session.qualityReport(stamp(75)).status)
        session.assertBalanced()
    }

    @Test fun `graceful stop processes queued input and completion refuses pending input`() {
        val session = collector.active()
        repeat(3) { session.offer(input("market", 60L + it)) }
        assertEquals(applied, session.requestStop(stamp(70)))
        assertEquals(CollectorTransition.REJECTED_PENDING_INPUT, session.completeStop(stamp(70)))
        assertEquals(0L, session.processNext()!!.ordinal)
        assertEquals(listOf(1L, 2L), session.drain().map { it.ordinal })
        assertEquals(applied, session.completeStop(stamp(71)))
        val other = collector.active(request("S2"))
        repeat(2) { other.offer(input("market", 80L + it)) }
        val result = other.stop(stamp(90))
        assertEquals(applied, result.transition); assertEquals(listOf(0L, 1L), result.frames.map { it.firstSequence })
        assertEquals(CollectorState.STOPPED, other.state)
    }

    @Test fun `a session can stop before activation`() {
        val session = collector.created()
        assertEquals(applied, session.stop(stamp(1)).transition)
        assertEquals(CollectorState.STOPPED, session.state); assertNull(session.snapshot().activatedAt)
    }

    @Test fun `duplicate start is refused and leaves the active session alone`() {
        val session = collector.active()
        session.offer(input("market", 60))
        val before = session.snapshot()
        for (request in listOf(request(), request("S2"))) {
            assertEquals(CollectorStart.Rejected(CollectorStartRejection.ACTIVE_SESSION), collector.start(request, stamp(61)))
        }
        assertEquals(before, session.snapshot()); assertEquals(1, collector.sessions.size)
    }

    @Test fun `new session after failure starts clean and the failure stays observable`() {
        val failed = collector.active()
        failed.feed("market", 60); failed.offer(input("market", 61))
        assertEquals(applied, failed.fail(stamp(62)))
        val evidence = failed.snapshot()
        assertEquals(CollectorState.FAILED, evidence.state); assertEquals(QualityReason.SESSION_FAILED, evidence.failure)
        assertEquals(1L, evidence.counters.discardedFrames); assertEquals(1L, evidence.counters.committedFrames)
        val next = collector.active(request("S2"), at = 70)
        assertEquals(0L, next.feed("market", 71).firstSequence)
        assertEquals(evidence, failed.snapshot())
        assertEquals(listOf(failed, next), collector.sessions)
        assertEquals(CollectorCounters(1, 1, 0, 0, 0, 0, 0, 1, 0, 0, 0), next.snapshot().counters)
    }

    @Test fun `stale session callbacks never affect a newer session`() {
        val old = collector.active()
        old.stop(stamp(50))
        val current = collector.active(request("S2"), at = 60)
        current.offer(input("market", 61))
        val before = current.snapshot()
        old.offer(input("market", 62)); old.processNext(); old.drain()
        for (action in listOf(old::activate, old::connectionLost, old::recover, old::fail, old::interrupt, old::requestStop,
            old::completeStop)) action(stamp(63))
        old.stop(stamp(64))
        assertEquals(before, current.snapshot()); assertEquals(CollectorState.COLLECTING, collector.state)
        assertEquals(CollectorState.STOPPED, old.state); assertTrue(writer.writes.isEmpty())
        assertEquals(1L, old.snapshot().counters.outsideCollectionFrames)
    }

    @Test fun `interrupted session discards queued input observably and reports it only from the interruption`() {
        val session = collector.active()
        session.feed("market", 60); session.offer(input("market", 70)); session.offer(input("market", 80))
        assertEquals(applied, session.interrupt(stamp(200)))
        assertEquals(QualityReason.SESSION_INTERRUPTED, session.snapshot().failure)
        assertEquals(2L, session.snapshot().counters.discardedFrames); assertEquals(0, session.snapshot().pendingFrames)
        assertEquals(1, writer.writes.size)
        val before = session.qualityReport(stamp(100))
        assertEquals(2L, before.observed!!.pendingFrames); assertEquals(0L, before.observed!!.rejectedFrames)
        val after = session.qualityReport(stamp(200))
        assertEquals(DatasetQualityStatus.DEGRADED, after.status); assertEquals(2L, after.observed!!.rejectedFrames)
        assertTrue(after.issues.map { it.reason }.containsAll(listOf(QualityReason.DISCARDED_AT_TERMINATION,
            QualityReason.SESSION_INTERRUPTED)))
        session.assertBalanced()
    }

    @Test fun `start requires matching source authorized scope unused identity and capacity`() {
        fun refusal(request: CollectorSessionRequest) = (collector.start(request, stamp(0)) as CollectorStart.Rejected).reason
        assertEquals(CollectorStartRejection.SOURCE_MISMATCH, refusal(request(config = testConfig)))
        assertEquals(CollectorStartRejection.SOURCE_MISMATCH, refusal(request().copy(assetClass = DatasetAssetClass.UNKNOWN)))
        for (symbols in listOf(emptyList(), listOf("SPY", "SPY"), listOf(" SPY"), listOf(""), List(33) { "S$it" })) {
            assertEquals(CollectorStartRejection.INVALID_SCOPE, refusal(request(symbols = symbols)))
        }
        writer.availability = SessionAvailability.ALREADY_PERSISTED
        assertEquals(CollectorStartRejection.SESSION_ID_ALREADY_PERSISTED, refusal(request()))
        writer.availability = SessionAvailability.UNAVAILABLE
        assertEquals(CollectorStartRejection.STORAGE_UNAVAILABLE, refusal(request()))
        writer.availability = SessionAvailability.UNUSED
        assertEquals(CollectorState.IDLE, collector.state); assertTrue(collector.sessions.isEmpty())
        val symbols = mutableListOf("SPY", "QQQ")
        val session = collector.created(request(symbols = symbols))
        symbols.add("OTHER")
        assertEquals(listOf("QQQ", "SPY"), session.request.symbols)
        session.stop(stamp(1))
        assertEquals(CollectorStartRejection.SESSION_ID_REUSED, refusal(request()))
        val bounded = OfflineMarketCollector(writer, CollectorLimits(maxSessions = 1))
        bounded.created().stop(stamp(1))
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.COLLECTOR_CAPACITY), bounded.start(request("S2"), stamp(2)))
    }

    @Test fun `control and unreadable frames consume no durable sequence`() {
        val session = collector.active()
        assertEquals(CollectorFrameDisposition.CONTROL, session.feed("control", 60).disposition)
        assertEquals(QualityReason.UNREADABLE_FRAME, session.feed("garbage", 61).reason)
        assertEquals(0L, session.feed("market:3", 62).firstSequence)
        assertEquals(CollectorFrameDisposition.CONTROL, session.feed("control", 63).disposition)
        assertEquals(3L, session.feed("market", 64).firstSequence)
        assertEquals(listOf(0L, 3L), writer.writes.map { it.sequence.value })
        assertEquals(4L, session.snapshot().nextSequence); session.assertBalanced()
    }

    @Test fun `recovery from a data problem does not invent a connection event`() {
        val session = collector.active()
        session.feed("garbage", 60)
        assertEquals(applied, session.recover(stamp(61)))
        assertEquals(CollectorState.COLLECTING, session.state); assertTrue(session.snapshot().events.isEmpty())
        session.connectionLost(stamp(62)); session.recover(stamp(63))
        session.feed("garbage", 64); session.recover(stamp(65))
        assertEquals(listOf(ObservedSignalKind.CONNECTION_LOST, ObservedSignalKind.CONNECTION_RECOVERED),
            session.snapshot().events.map { it.kind })
    }

    @Test fun `provider error control degrades the session and its report`() {
        val session = collector.active()
        assertEquals(CollectorFrameDisposition.CONTROL, session.feed("error", 60).disposition)
        assertEquals(CollectorState.DEGRADED, session.state); assertEquals(1L, session.snapshot().counters.providerErrors)
        val report = session.qualityReport(stamp(60))
        assertEquals(DatasetQualityStatus.DEGRADED, report.status); assertEquals(1L, report.observed!!.providerErrors)
    }

    @ParameterizedTest @EnumSource(EvidenceRejection::class)
    fun `each writer refusal is typed keeps the sequence and ends the session only when fatal`(rejection: EvidenceRejection) {
        val session = collector.active()
        session.feed("market", 60)
        writer.rejection = rejection
        session.offer(input("market:2", 70)); session.offer(input("market", 80))
        val refused = session.processNext()!!
        // An unknown outcome is not a rejection: it has its own disposition and count.
        assertEquals(if (rejection == EvidenceRejection.PERSISTENCE_UNCONFIRMED) CollectorFrameDisposition.UNCONFIRMED
            else CollectorFrameDisposition.REJECTED, refused.disposition)
        assertNull(refused.firstSequence)
        assertEquals(0, refused.receipts)
        val expected = if (rejection == EvidenceRejection.INVALID_INPUT) QualityReason.INVALID_FIELD
            else QualityReason.valueOf(rejection.name)
        assertEquals(expected, refused.reason)
        assertEquals(1L, session.snapshot().nextSequence)
        writer.rejection = null
        if (rejection.endsSession) {
            assertEquals(CollectorState.FAILED, session.state); assertEquals(expected, session.snapshot().failure)
            assertNull(session.processNext()); assertEquals(1L, session.snapshot().counters.discardedFrames)
        } else {
            assertEquals(CollectorState.DEGRADED, session.state)
            assertEquals(1L, session.processNext()!!.firstSequence)
            assertEquals(CollectorState.DEGRADED, session.state)
        }
        session.assertBalanced()
    }

    @Test fun `writer exception leaves persistence unconfirmed and quality unknown`() {
        val session = collector.active()
        writer.failWrite = true
        assertEquals(QualityReason.PERSISTENCE_UNCONFIRMED, session.feed("market", 60).reason)
        assertEquals(CollectorState.FAILED, session.state)
        val report = session.qualityReport(stamp(60))
        assertEquals(DatasetQualityStatus.UNKNOWN, report.status); assertNull(report.persisted)
    }

    @Test fun `inspection exception fails the session without writing`() {
        val session = collector.active()
        writer.failInspect = true
        assertEquals(QualityReason.UNREADABLE_FRAME, session.feed("market", 60).reason)
        assertEquals(CollectorState.FAILED, session.state); assertTrue(writer.writes.isEmpty())
    }

    @Test fun `acknowledgement that does not match the requested positions cannot advance the sequence`() {
        val session = collector.active()
        writer.acknowledgementShift = 1
        assertEquals(QualityReason.PERSISTENCE_UNCONFIRMED, session.feed("market", 60).reason)
        assertEquals(CollectorState.FAILED, session.state); assertEquals(0L, session.snapshot().nextSequence)
        assertEquals(0L, session.snapshot().counters.committedFrames)
    }

    @Test fun `queue overflow is explicit exact and never acknowledged`() {
        val bounded = OfflineMarketCollector(writer, CollectorLimits(maxQueuedFrames = 2)).active()
        val offers = (0..4).map { bounded.offer(input("market", 60L + it)) }
        assertEquals(listOf(CollectorOfferStatus.QUEUED, CollectorOfferStatus.QUEUED, CollectorOfferStatus.OVERFLOW,
            CollectorOfferStatus.OVERFLOW, CollectorOfferStatus.OVERFLOW), offers.map { it.status })
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L), offers.map { it.ordinal })
        assertEquals(CollectorState.DEGRADED, bounded.state); assertEquals(2, bounded.snapshot().pendingFrames)
        assertEquals(3L, bounded.snapshot().counters.overflowFrames); bounded.assertBalanced()
        assertTrue(writer.writes.isEmpty())
        assertEquals(2, bounded.drain().size); assertEquals(2, writer.writes.size)
        assertEquals(CollectorOfferStatus.QUEUED, bounded.offer(input("market", 70)).status)
        val report = bounded.qualityReport(stamp(70))
        assertEquals(DatasetQualityStatus.DEGRADED, report.status)
        assertEquals(3L, report.observed!!.overflowFrames); assertEquals(1L, report.observed!!.pendingFrames)
        assertTrue(QualityIssueCount(QualityReason.QUEUE_OVERFLOW, 3) in report.issues)
    }

    @Test fun `queued character bound and oversized frame are refused without retaining text`() {
        val bounded = OfflineMarketCollector(writer, CollectorLimits(maxQueuedChars = 10)).active()
        assertEquals(CollectorOfferStatus.QUEUED, bounded.offer(input("market", 60)).status)
        assertEquals(CollectorOfferStatus.OVERFLOW, bounded.offer(input("market", 61)).status)
        bounded.drain()
        assertEquals(CollectorOfferStatus.QUEUED, bounded.offer(input("market", 62)).status)
        val large = collector.active()
        assertEquals(CollectorOfferStatus.FRAME_TOO_LARGE, large.offer(input("S".repeat(16_385), 60)).status)
        assertEquals(0, large.snapshot().pendingFrames)
        assertEquals(QualityReason.FRAME_TOO_LARGE, large.snapshot().diagnostics.single().reason)
        assertFalse(large.snapshot().toString().contains("SSSS"))
        assertEquals("CollectorInput(chars=6, receivedAt=${stamp(1)}, availableAt=${stamp(1)})", input("SECRET", 1).toString())
    }

    @Test fun `accepted receipt capacity refuses the whole frame before writing`() {
        val bounded = OfflineMarketCollector(writer, CollectorLimits(maxAcceptedReceipts = 3)).active()
        bounded.feed("market:2", 60)
        assertEquals(QualityReason.SESSION_CAPACITY, bounded.feed("market:2", 61).reason)
        assertEquals(1, writer.writes.size)
        assertEquals(2L, bounded.feed("market", 62).firstSequence)
        assertEquals(CollectorState.DEGRADED, bounded.state)
    }

    @Test fun `full event log stops accepting input and makes input counts unknown`() {
        val bounded = OfflineMarketCollector(writer, CollectorLimits(maxRecordedEvents = 2)).active()
        bounded.feed("market", 60); bounded.feed("market", 61)
        repeat(3) { assertEquals(CollectorOfferStatus.SESSION_CAPACITY, bounded.offer(input("market", 70L + it)).status) }
        bounded.connectionLost(stamp(80))
        val snapshot = bounded.snapshot()
        assertEquals(3L, snapshot.counters.overflowFrames); assertEquals(4L, snapshot.counters.unrecordedEvents)
        assertEquals(2, writer.writes.size); bounded.assertBalanced()
        val report = bounded.qualityReport(stamp(90))
        assertEquals(DatasetQualityStatus.DEGRADED, report.status); assertNull(report.observed)
        assertEquals(2L, report.persisted!!.receipts)
        assertTrue(QualityLimitation.OBSERVATION_LOG_TRUNCATED in report.limitations)
        assertNotNull(bounded.qualityReport(stamp(65)).observed)
        assertEquals(CollectorTransition.APPLIED, bounded.interrupt(stamp(99)))
        assertTrue(bounded.qualityReport(stamp(99)).issues.any { it.reason == QualityReason.SESSION_INTERRUPTED })
    }

    @Test fun `queued input keeps its place in the log even when a provider error arrives`() {
        val bounded = OfflineMarketCollector(writer, CollectorLimits(maxRecordedEvents = 1)).active()
        bounded.offer(input("error", 60))
        bounded.drain()
        assertEquals(1L, bounded.snapshot().counters.controlFrames)
        assertEquals(1L, bounded.snapshot().counters.unrecordedEvents)
        assertEquals(DatasetQualityStatus.DEGRADED, bounded.qualityReport(stamp(60)).status)
    }

    @Test fun `receipt clock regression is diagnosed without reordering`() {
        val session = collector.active()
        session.offer(input("market", 100)); session.offer(input("market", 90, 100)); session.offer(input("market", 95, 101))
        assertEquals(listOf(0L, 1L, 2L), session.drain().map { it.ordinal })
        assertEquals(listOf(QualityReason.CLOCK_REGRESSION, QualityReason.CLOCK_REGRESSION),
            session.snapshot().diagnostics.map { it.reason })
        val report = session.qualityReport(stamp(101))
        assertEquals(0L, report.observed!!.availabilityRegressions)
        assertEquals(2L, report.observed!!.clockRegressions); assertEquals(DatasetQualityStatus.DEGRADED, report.status)
    }

    @Test fun `limits can be lowered but never raised`() {
        for (build in listOf<() -> CollectorLimits>({ CollectorLimits(maxQueuedFrames = 65) },
            { CollectorLimits(maxQueuedChars = 262_145) }, { CollectorLimits(maxRecordedEvents = 4_097) },
            { CollectorLimits(maxAcceptedReceipts = 4_097) }, { CollectorLimits(maxSessions = 65) },
            { CollectorLimits(maxQueuedFrames = 0) })) {
            assertThrows(IllegalArgumentException::class.java) { build() }
        }
    }
}
