package com.vela.android.lab.core.marketdataset.quality

import com.vela.android.lab.core.marketdataset.domain.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class DatasetQualityEvaluatorTest {
    private val real = MarketSourceIdentity(MarketProviderId.ALPACA, MarketFeedId.IEX, MarketSourceClass.REAL_PROVIDER)
    private fun at(second: Long) = MarketTimestamp(second, 0)

    private fun input(frames: List<ObservedFrame> = emptyList(), ended: Long? = 600, signals: List<ObservedSignal> = emptyList(),
        symbols: List<String> = listOf("SPY"), source: MarketSourceIdentity = real,
        assetClass: DatasetAssetClass = DatasetAssetClass.EQUITY, unrecorded: Long? = null) = SessionQualityInput(
        IngestSessionId("Q"), source, assetClass, symbols, at(0), at(0), ended?.let(::at), frames, signals, unrecorded?.let(::at))

    private fun bar(minute: Long, sequence: Long = minute, kind: ObservedEvidenceKind = ObservedEvidenceKind.NEW_BAR,
        available: Long = (minute + 1) * 60, symbol: String = "SPY", outOfOrder: Boolean = false) = ObservedFrame(at(available),
        ObservedDisposition.COMMITTED, receipts = listOf(ObservedReceipt(sequence, symbol, kind, at(minute * 60), at(available), outOfOrder)))

    private fun refused(reason: QualityReason, observed: Long, bars: List<ObservedBarSlot> = emptyList()) =
        ObservedFrame(at(observed), ObservedDisposition.REJECTED, reason, rejectedBars = bars)

    private fun evaluate(input: SessionQualityInput, cutoff: Long = 600) = DatasetQualityEvaluator.evaluate(input, at(cutoff))

    @Test fun `no evidence never claims quality`() {
        for (ended in listOf(null, 600L)) {
            val report = evaluate(input(ended = ended))
            assertEquals(DatasetQualityStatus.NO_DATA, report.status)
            assertEquals(0L, report.persisted!!.receipts); assertNull(report.persisted!!.highestSequence)
            assertEquals(0L, report.coverage.single().observedMinutes)
            assertEquals(QualityPolicyVersion(5), report.policyVersion)
        }
        val control = evaluate(input(listOf(ObservedFrame(at(60), ObservedDisposition.CONTROL))))
        assertEquals(DatasetQualityStatus.NO_DATA, control.status)
        assertEquals(1L, control.observed!!.controlFrames); assertEquals(0L, control.observed!!.dataFrames)
    }

    @Test fun `cutoff before the session is unknown`() {
        assertEquals(DatasetQualityStatus.UNKNOWN, DatasetQualityEvaluator.evaluate(input(), at(-1)).status)
    }

    @Test fun `before the session nothing is counted covered or reported as zero`() {
        val frames = listOf(bar(0, available = 60), refused(QualityReason.INVALID_FIELD, -5))
        val report = DatasetQualityEvaluator.evaluate(input(frames, signals = listOf(
            ObservedSignal(at(-3), ObservedSignalKind.CONNECTION_LOST))), at(-1))
        assertEquals(DatasetQualityStatus.UNKNOWN, report.status)
        assertNull(report.persisted); assertNull(report.observed); assertNull(report.activatedAt); assertNull(report.endedAt)
        assertTrue(report.coverage.isEmpty()); assertTrue(report.issues.isEmpty())
        assertTrue(QualityLimitation.SESSION_NOT_STARTED in report.limitations)
        assertFalse(QualityLimitation.SESSION_OPEN in report.limitations)
        // From the start on, an observed empty session has real zeros.
        val started = evaluate(input(ended = null), 0)
        assertEquals(DatasetQualityStatus.NO_DATA, started.status)
        assertEquals(0L, started.persisted!!.receipts); assertEquals(0L, started.observed!!.dataFrames)
        assertFalse(QualityLimitation.SESSION_NOT_STARTED in started.limitations)
    }

    @Test fun `truncated refusal detail is a limitation and no gap is called unexplained`() {
        val dropped = ObservedFrame(at(900), ObservedDisposition.REJECTED, QualityReason.UNRESOLVED_PARENT,
            rejectedBarsTruncated = true)
        val frames = listOf(bar(0), bar(2, sequence = 1), dropped)
        val before = evaluate(input(frames, ended = 1000), 600)
        assertFalse(before.rejectedBarDetailTruncated)
        assertEquals(listOf(GapCause.UNEXPLAINED), before.coverage.single().missing.single().causes)
        val after = evaluate(input(frames, ended = 1000), 1000)
        assertTrue(after.rejectedBarDetailTruncated)
        assertTrue(QualityLimitation.REJECTED_BAR_DETAIL_TRUNCATED in after.limitations)
        assertEquals(listOf(GapCause.REJECTION_DETAIL_TRUNCATED), after.coverage.single().missing.single().causes)
    }

    @Test fun `availability regressions are counted once per frame and degrade`() {
        val flagged = ObservedFrame(at(100), ObservedDisposition.REJECTED, QualityReason.AVAILABILITY_CLOCK_REGRESSION,
            availabilityRegression = true)
        val byWriter = refused(QualityReason.AVAILABILITY_CLOCK_REGRESSION, 110)
        val pending = ObservedFrame(at(120), ObservedDisposition.PENDING, availabilityRegression = true)
        val report = evaluate(input(listOf(bar(0), flagged, byWriter, pending)))
        assertEquals(DatasetQualityStatus.DEGRADED, report.status)
        assertEquals(3L, report.observed!!.availabilityRegressions); assertEquals(0L, report.observed!!.clockRegressions)
        assertEquals(listOf(QualityIssueCount(QualityReason.AVAILABILITY_CLOCK_REGRESSION, 3)), report.issues)
    }

    @Test fun `contiguous accepted minutes of an ended session are complete only within the observed scope`() {
        val report = evaluate(input(listOf(bar(0), bar(1), bar(2))))
        assertEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, report.status)
        assertEquals(3L, report.persisted!!.newBars); assertEquals(2L, report.persisted!!.highestSequence)
        assertEquals(SymbolCoverage("SPY", 3, at(0), at(120), emptyList()), report.coverage.single())
        assertTrue(report.limitations.containsAll(listOf(QualityLimitation.PROVIDER_COMPLETENESS_NOT_PROVEN,
            QualityLimitation.MARKET_CALENDAR_UNAVAILABLE, QualityLimitation.EDGES_OUTSIDE_OBSERVED_BARS_NOT_ASSESSED,
            QualityLimitation.FINALITY_NOT_ESTABLISHED, QualityLimitation.NO_TRADING_OR_TRAINING_AUTHORIZATION,
            QualityLimitation.OBSERVATIONS_NOT_DURABLE)))
        assertFalse(QualityLimitation.NON_REAL_SOURCE_EXCLUDED_FROM_REAL_LEARNING in report.limitations)
        assertFalse(QualityLimitation.SESSION_OPEN in report.limitations)
    }

    @Test fun `open session pending input missing symbol and non bar evidence stay partial`() {
        assertEquals(DatasetQualityStatus.PARTIAL, evaluate(input(listOf(bar(0)), ended = null)).status)
        assertEquals(DatasetQualityStatus.PARTIAL,
            evaluate(input(listOf(bar(0), ObservedFrame(at(120), ObservedDisposition.PENDING)))).status)
        val missing = evaluate(input(listOf(bar(0)), symbols = listOf("SPY", "QQQ")))
        assertEquals(DatasetQualityStatus.PARTIAL, missing.status)
        assertEquals(listOf("QQQ", "SPY"), missing.coverage.map { it.symbol }); assertEquals(0L, missing.coverage.first().observedMinutes)
        val quotes = evaluate(input(listOf(bar(0, kind = ObservedEvidenceKind.NON_BAR))))
        assertEquals(DatasetQualityStatus.PARTIAL, quotes.status)
        assertTrue(QualityLimitation.NON_BAR_DUPLICATES_NOT_EVALUATED in quotes.limitations)
    }

    @Test fun `an interior gap without evidence is partial and unexplained not a provider failure`() {
        val report = evaluate(input(listOf(bar(0), bar(4, sequence = 1))))
        assertEquals(DatasetQualityStatus.PARTIAL, report.status); assertTrue(report.issues.isEmpty())
        assertEquals(MissingMinuteRange(at(60), at(180), 3, listOf(GapCause.UNEXPLAINED)), report.coverage.single().missing.single())
        assertNull(report.coverage.single().missing.single().marketClosed, "no verified calendar: closure is unknown")
        assertTrue(QualityLimitation.MARKET_CALENDAR_UNAVAILABLE in report.limitations)
    }

    @Test fun `gap causes separate identified rejection overflow unidentified rejection and interruption`() {
        val identified = refused(QualityReason.UNRESOLVED_PARENT, 900, listOf(ObservedBarSlot("SPY", at(60))))
        val other = refused(QualityReason.INVALID_FIELD, 100, listOf(ObservedBarSlot("SPY", at(600))))
        fun causes(vararg frames: ObservedFrame, signals: List<ObservedSignal> = emptyList()) =
            evaluate(input(listOf(bar(0), bar(2, sequence = 1)) + frames, ended = 1000, signals = signals), 1000)
                .coverage.single().missing.single().causes
        assertEquals(listOf(GapCause.REJECTED_INPUT_FOR_INTERVAL), causes(identified))
        assertEquals(listOf(GapCause.UNEXPLAINED), causes(other))
        assertEquals(listOf(GapCause.UNIDENTIFIED_REJECTION_NEARBY), causes(refused(QualityReason.UNREADABLE_FRAME, 100)))
        assertEquals(listOf(GapCause.OVERFLOW_NEARBY), causes(refused(QualityReason.QUEUE_OVERFLOW, 100)))
        assertEquals(listOf(GapCause.UNEXPLAINED), causes(refused(QualityReason.QUEUE_OVERFLOW, 500)))
        fun lost(second: Long) = ObservedSignal(at(second), ObservedSignalKind.CONNECTION_LOST)
        fun back(second: Long) = ObservedSignal(at(second), ObservedSignalKind.CONNECTION_RECOVERED)
        assertEquals(listOf(GapCause.CONNECTION_INTERRUPTION_NEARBY), causes(signals = listOf(lost(90), back(100))))
        assertEquals(listOf(GapCause.CONNECTION_INTERRUPTION_NEARBY), causes(signals = listOf(lost(10))))
        assertEquals(listOf(GapCause.UNEXPLAINED), causes(signals = listOf(lost(10), back(20))))
        assertEquals(listOf(GapCause.UNEXPLAINED), causes(signals = listOf(lost(300), back(400))))
        assertEquals(listOf(GapCause.REJECTED_INPUT_FOR_INTERVAL, GapCause.OVERFLOW_NEARBY),
            causes(identified, refused(QualityReason.QUEUE_OVERFLOW, 100)))
    }

    @ParameterizedTest @EnumSource(QualityReason::class)
    fun `every reason is reported and only accepted ordering notes leave quality intact`(reason: QualityReason) {
        val report = evaluate(input(listOf(bar(0), refused(reason, 90))))
        assertEquals(listOf(QualityIssueCount(reason, 1)), report.issues)
        val expected = when {
            reason == QualityReason.PERSISTENCE_UNCONFIRMED ||
                reason == QualityReason.PERSISTENCE_RECONCILIATION_REQUIRED ||
                reason == QualityReason.RECONCILIATION_PENDING -> DatasetQualityStatus.UNKNOWN
            reason == QualityReason.OUT_OF_ORDER_EVENT -> DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE
            else -> DatasetQualityStatus.DEGRADED
        }
        assertEquals(expected, report.status)
    }

    @Test fun `counters separate rejection categories duplicates late updates and ordering`() {
        val report = evaluate(input(listOf(bar(0), bar(0, 1, ObservedEvidenceKind.DUPLICATE_BAR, available = 70),
            bar(0, 2, ObservedEvidenceKind.BAR_CORRECTION, available = 80), bar(1, 3, outOfOrder = true),
            refused(QualityReason.UNSUPPORTED_PROVIDER_FIELDS, 90), refused(QualityReason.INVALID_TIMESTAMP, 91),
            refused(QualityReason.UNRESOLVED_PARENT, 92), refused(QualityReason.PROVIDER_ID_CONFLICT, 93),
            refused(QualityReason.QUEUE_OVERFLOW, 94),
            ObservedFrame(at(95), ObservedDisposition.CONTROL, clockRegression = true)),
            signals = listOf(ObservedSignal(at(96), ObservedSignalKind.CONNECTION_LOST),
                ObservedSignal(at(97), ObservedSignalKind.CONNECTION_RECOVERED),
                ObservedSignal(at(98), ObservedSignalKind.PROVIDER_ERROR))))
        assertEquals(AcknowledgedEvidence(4, 2, 1, 1, 0, 3), report.persisted)
        assertEquals(ObservedInput(dataFrames = 9, committedFrames = 4, controlFrames = 1, rejectedFrames = 5, pendingFrames = 0,
            unsupportedProviderFieldFrames = 1, invalidTimestampFrames = 1, clockRegressions = 1, availabilityRegressions = 0, outOfOrderEvents = 1,
            unresolvedRevisionFrames = 1, storageConflictFrames = 1, overflowFrames = 1, connectionInterruptions = 1,
            providerErrors = 1), report.observed)
        assertEquals(report.issues.map { it.reason }.sortedBy { it.ordinal }, report.issues.map { it.reason })
        assertEquals(DatasetQualityStatus.DEGRADED, report.status)
    }

    @Test fun `unconfirmed persistence reports unknown facts instead of zero`() {
        val report = evaluate(input(listOf(bar(0), refused(QualityReason.PERSISTENCE_UNCONFIRMED, 90))))
        assertEquals(DatasetQualityStatus.UNKNOWN, report.status)
        assertNull(report.persisted); assertTrue(report.coverage.isEmpty())
        assertNotNull(report.observed)
        assertEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, evaluate(input(listOf(bar(0),
            refused(QualityReason.PERSISTENCE_UNCONFIRMED, 900))), 600).status)
    }

    @Test fun `truncated log makes input counts unknown from that time only`() {
        val truncated = input(listOf(bar(0), bar(2, sequence = 1)), unrecorded = 150)
        val after = evaluate(truncated)
        assertEquals(DatasetQualityStatus.DEGRADED, after.status); assertNull(after.observed)
        assertEquals(2L, after.persisted!!.receipts)
        assertTrue(QualityLimitation.OBSERVATIONS_NOT_DURABLE in after.limitations)
        assertTrue(QualityLimitation.OBSERVATION_LOG_TRUNCATED in after.limitations)
        assertEquals(listOf(GapCause.OVERFLOW_NEARBY), after.coverage.single().missing.single().causes)
        val before = evaluate(truncated, 100)
        assertNotNull(before.observed); assertFalse(QualityLimitation.OBSERVATION_LOG_TRUNCATED in before.limitations)
    }

    @Test fun `historical cutoff excludes later evidence signals and termination`() {
        val discarded = ObservedFrame(at(100), ObservedDisposition.REJECTED, QualityReason.DISCARDED_AT_TERMINATION,
            decidedAt = at(300))
        val full = input(listOf(bar(0), discarded, bar(5, sequence = 1)), ended = 360,
            signals = listOf(ObservedSignal(at(300), ObservedSignalKind.SESSION_FAILED)))
        val early = evaluate(full, 200)
        assertEquals(DatasetQualityStatus.PARTIAL, early.status); assertNull(early.endedAt)
        assertEquals(1L, early.observed!!.pendingFrames); assertEquals(0L, early.observed!!.rejectedFrames)
        assertTrue(early.issues.isEmpty()); assertEquals(1L, early.persisted!!.receipts)
        // Evidence that did not exist yet cannot change an earlier report.
        assertEquals(early, evaluate(input(listOf(bar(0), discarded), ended = null), 200))
        val late = evaluate(full, 600)
        assertEquals(DatasetQualityStatus.DEGRADED, late.status); assertEquals(at(360), late.endedAt)
        assertEquals(1L, late.observed!!.rejectedFrames); assertEquals(0L, late.observed!!.pendingFrames)
    }

    @Test fun `report is deterministic and independent of record order`() {
        val frames = listOf(bar(0), bar(3, sequence = 1), refused(QualityReason.INVALID_FIELD, 100),
            refused(QualityReason.QUEUE_OVERFLOW, 110))
        val expected = evaluate(input(frames, symbols = listOf("SPY", "QQQ")))
        assertEquals(expected, evaluate(input(frames, symbols = listOf("SPY", "QQQ"))))
        assertEquals(expected, evaluate(input(frames.reversed(), symbols = listOf("QQQ", "SPY"))))
        assertThrows(UnsupportedOperationException::class.java) { (expected.issues as MutableList).clear() }
    }

    @Test fun `synthetic and unknown sources are marked as excluded from real learning`() {
        val synthetic = input(listOf(bar(0)), source = MarketSourceIdentity(MarketProviderId.ALPACA, MarketFeedId.TEST,
            MarketSourceClass.SYNTHETIC), assetClass = DatasetAssetClass.SYNTHETIC)
        val unknown = input(listOf(bar(0)), source = MarketSourceIdentity(MarketProviderId.ALPACA, MarketFeedId.UNKNOWN,
            MarketSourceClass.UNKNOWN), assetClass = DatasetAssetClass.UNKNOWN)
        for (candidate in listOf(synthetic, unknown)) {
            assertTrue(QualityLimitation.NON_REAL_SOURCE_EXCLUDED_FROM_REAL_LEARNING in evaluate(candidate).limitations)
        }
    }

    @Test fun `very distant observed minutes are counted arithmetically`() {
        val far = 1_000_000_000L
        val report = DatasetQualityEvaluator.evaluate(input(listOf(bar(0), bar(far, sequence = 1)), ended = (far + 2) * 60),
            at((far + 2) * 60))
        assertEquals(far - 1, report.coverage.single().missing.single().minutes)
    }
}
