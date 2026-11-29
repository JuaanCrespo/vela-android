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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** 3.a.5 audit findings M1, L1 and L3 at the session boundary. Disposable databases and a storage-free double. */
class CollectorTimingAndTruncationTest {
    @TempDir lateinit var temp: Path
    private val opened = mutableListOf<MarketDatasetStore>()

    private class Rig(val sql: JdbcMarketConnection, val store: MarketDatasetStore, val collector: OfflineMarketCollector)

    private fun rig(): Rig {
        val sql = JdbcMarketConnection(temp.resolve("timing-${opened.size}.db"))
        val store = MarketDatasetStore.open(sql, DatasetId("3a6-collector")).also { opened += it }
        return Rig(sql, store, OfflineMarketCollector(StoreBackedEvidenceWriter(store, iexConfig)))
    }

    @AfterEach fun close() = opened.forEach { it.close() }

    private fun Rig.dump() = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }

    @Test fun `M1 the reproduced late availability is refused and committed state is preserved`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60); session.feed(minuteBar(0, "3", "u"), 120)
        session.feed(minuteBar(0, "3", "u"), received = 150, available = 200)
        val before = rig.dump()
        val refused = session.feed(minuteBar(0, "2.5", "u"), received = 150, available = 170)
        assertEquals(CollectorFrameDisposition.REJECTED, refused.disposition)
        assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION, refused.reason); assertNull(refused.firstSequence)
        assertEquals(before, rig.dump()); assertEquals(3L, session.snapshot().nextSequence)
        assertEquals(CollectorState.DEGRADED, session.state)
        session.stop(stamp(210))
        val report = session.qualityReport(stamp(210))
        assertEquals(DatasetQualityStatus.DEGRADED, report.status, "a regression never leaves a healthy report")
        assertEquals(1L, report.observed!!.availabilityRegressions); assertEquals(0L, report.observed!!.clockRegressions)
        assertEquals(listOf(QualityIssueCount(QualityReason.AVAILABILITY_CLOCK_REGRESSION, 1)), report.issues)
        assertEquals(1L, report.observed!!.rejectedFrames)
        session.assertBalanced()
    }

    @Test fun `M1 equality older event time and receipt regression are distinct from an availability regression`() {
        val rig = rig()
        val session = rig.collector.active()
        assertNotNull(session.feed(minuteBar(5), received = 300, available = 360).firstSequence)
        assertNotNull(session.feed(minuteBar(1), received = 300, available = 360).firstSequence,
            "equal availability, older event time")
        assertNotNull(session.feed(minuteBar(2), received = 299, available = 360).firstSequence, "older receipt clock")
        assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION,
            session.feed(minuteBar(7), received = 300, available = 359).reason, "even a newer event time")
        val report = session.qualityReport(stamp(360))
        assertEquals(1L, report.observed!!.clockRegressions); assertEquals(1L, report.observed!!.availabilityRegressions)
        assertEquals(3L, report.persisted!!.receipts); assertEquals(2L, report.observed!!.outOfOrderEvents)
        // Declared times are stored exactly as given.
        assertEquals(listOf("360", "360", "360"), rig.sql.query("SELECT available_sec FROM raw_receipts ORDER BY sequence")
            .map { it["available_sec"] })
        assertEquals(listOf("300", "300", "299"), rig.sql.query("SELECT received_sec FROM raw_receipts ORDER BY sequence")
            .map { it["received_sec"] })
    }

    @Test fun `M1 every kind of frame with a regressed availability is recorded and refused`() {
        val writer = FakeEvidenceWriter()
        val session = OfflineMarketCollector(writer).active()
        session.feed("market", 100)
        for ((index, text) in listOf("control", "error", "garbage", "market").withIndex()) {
            val result = session.feed(text, received = 100 + index.toLong(), available = 99)
            assertEquals(CollectorFrameDisposition.REJECTED, result.disposition, text)
            // An unreadable frame keeps that reason; its regression is still counted.
            assertEquals(if (text == "garbage") QualityReason.UNREADABLE_FRAME else QualityReason.AVAILABILITY_CLOCK_REGRESSION,
                result.reason, text)
        }
        assertEquals(1, writer.writes.size)
        val report = session.qualityReport(stamp(200))
        assertEquals(4L, report.observed!!.availabilityRegressions); assertEquals(1L, report.observed!!.providerErrors)
        session.assertBalanced()
    }

    @Test fun `M1 a regressed frame never changes a report captured at an earlier boundary`() {
        val session = OfflineMarketCollector(FakeEvidenceWriter()).active()
        session.feed("market", 100); session.feed("market", 200)
        val captured = session.observationBoundary()
        val earlier = session.qualityReport(stamp(150), captured)
        session.feed("market", received = 200, available = 120)
        assertEquals(earlier, session.qualityReport(stamp(150), captured))
        // The refused input declared availability 120, so a report evaluated now cannot leave it out of 150.
        val later = session.qualityReport(stamp(150))
        assertNotEquals(earlier, later)
        assertEquals(DatasetQualityStatus.DEGRADED, later.status)
        assertNull(later.persisted); assertNull(later.observed); assertTrue(later.coverage.isEmpty())
        assertTrue(QualityLimitation.HISTORICAL_ACCOUNTING_UNAVAILABLE in later.limitations)
        assertTrue(later.issues.map { it.reason }.containsAll(listOf(QualityReason.AVAILABILITY_CLOCK_REGRESSION,
            QualityReason.OBSERVATION_ORDER_INCONSISTENT)))
        assertEquals(DatasetQualityStatus.DEGRADED, session.qualityReport(stamp(200)).status)
        assertEquals(listOf(stamp(200)), session.snapshot().diagnostics.map { it.at })
    }

    @Test fun `M1 a refusal whose every declared time is after a cutoff leaves that content unchanged`() {
        val session = OfflineMarketCollector(FakeEvidenceWriter()).active()
        session.feed("market", 100); session.feed("market", 200)
        val earlier = session.qualityReport(stamp(150))
        session.feed("market", received = 300, available = 180)
        assertEquals(earlier.copy(observationBoundary = null),
            session.qualityReport(stamp(150)).copy(observationBoundary = null))
        assertEquals(1L, session.currentQualityReport().observed!!.rejectedFrames)
    }

    @Test fun `M1 queued overflowed and discarded input keeps its regression visible`() {
        val session = OfflineMarketCollector(FakeEvidenceWriter(), CollectorLimits(maxQueuedFrames = 1)).active()
        session.feed("market", 100)
        session.offer(input("market", 90))
        assertEquals(1L, session.qualityReport(stamp(100)).observed!!.availabilityRegressions, "while pending")
        assertEquals(CollectorOfferStatus.OVERFLOW, session.offer(input("market", 80)).status)
        session.interrupt(stamp(110))
        assertEquals(2L, session.qualityReport(stamp(110)).observed!!.availabilityRegressions)
        assertEquals(2, session.snapshot().diagnostics.count { it.reason == QualityReason.AVAILABILITY_CLOCK_REGRESSION })
    }

    @Test fun `M1 the availability clock continues across the sessions of one collector`() {
        val rig = rig()
        val first = rig.collector.active()
        first.feed(minuteBar(0), 200); first.stop(stamp(210))
        val second = rig.collector.active(request("S2"), at = 220)
        val before = rig.dump()
        assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION, second.feed(minuteBar(1), 199).reason)
        assertEquals(before, rig.dump())
        assertEquals(DatasetQualityStatus.DEGRADED, second.qualityReport(stamp(220)).status)
        assertEquals(0L, second.feed(minuteBar(1), 200).firstSequence)
    }

    @Test fun `M1 a writer shared with another collector still refuses and the report degrades`() {
        val rig = rig()
        val writer = StoreBackedEvidenceWriter(rig.store, iexConfig)
        OfflineMarketCollector(writer).active().feed(minuteBar(0), 200)
        val other = OfflineMarketCollector(writer).active(request("OTHER"))
        assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION, other.feed(minuteBar(1), 150).reason)
        assertEquals(CollectorState.DEGRADED, other.state)
        assertEquals(1L, other.qualityReport(stamp(200)).observed!!.availabilityRegressions)
        assertEquals(1L, rig.sql.count("raw_receipts"))
    }

    /** Minutes 1, 2 and 3 are refused one frame each, between accepted minutes 0 and 4 and with minute 10 refused after. */
    private fun truncation(limit: Int, refused: Int): OfflineCollectorSession {
        val writer = FakeCommitOrRefuse()
        val session = OfflineMarketCollector(writer, CollectorLimits(maxRejectedBarSlots = limit)).active()
        session.feed(minuteBar(0), 60)
        writer.refuse = true
        for (minute in 0 until refused) session.feed(minuteBar(10L + minute, type = "u"), 70)
        writer.refuse = false
        session.feed(minuteBar(2), 180); session.stop(stamp(190))
        return session
    }

    @ParameterizedTest @ValueSource(ints = [2, 3, 4])
    fun `L1 refused detail is flagged exactly when it exceeds its bound`(refused: Int) {
        val session = truncation(limit = 3, refused = refused)
        val truncated = refused > 3
        val report = session.qualityReport(stamp(190))
        assertEquals(truncated, session.snapshot().rejectedBarDetailTruncated)
        assertEquals(truncated, report.rejectedBarDetailTruncated)
        assertEquals(truncated, QualityLimitation.REJECTED_BAR_DETAIL_TRUNCATED in report.limitations)
        assertEquals(refused.toLong(), report.observed!!.rejectedFrames, "frame counts stay exact")
        val causes = report.coverage.single().missing.single().causes
        assertEquals(if (truncated) listOf(GapCause.REJECTION_DETAIL_TRUNCATED) else listOf(GapCause.UNEXPLAINED), causes)
    }

    @Test fun `L1 a frame whose minutes were dropped is never described as unreadable or unexplained`() {
        val writer = FakeCommitOrRefuse()
        val session = OfflineMarketCollector(writer, CollectorLimits(maxRejectedBarSlots = 1)).active()
        session.feed(minuteBar(0), 60)
        writer.refuse = true
        session.feed(minuteBar(9, type = "u"), 70)
        session.feed(minuteBar(1, type = "u"), 120)
        writer.refuse = false
        session.feed(minuteBar(2), 180); session.stop(stamp(190))
        assertEquals(listOf(GapCause.REJECTION_DETAIL_TRUNCATED),
            session.qualityReport(stamp(190)).coverage.single().missing.single().causes)
    }

    @Test fun `L1 truncation after the cutoff does not touch an earlier report`() {
        val writer = FakeCommitOrRefuse()
        val session = OfflineMarketCollector(writer, CollectorLimits(maxRejectedBarSlots = 1)).active()
        session.feed(minuteBar(0), 60); session.feed(minuteBar(2), 90)
        writer.refuse = true
        session.feed(minuteBar(9, type = "u"), 100)
        val captured = session.observationBoundary()
        val before = session.qualityReport(stamp(100), captured)
        session.feed(minuteBar(8, type = "u"), 300)
        assertEquals(before, session.qualityReport(stamp(100), captured))
        assertEquals(before.copy(observationBoundary = null),
            session.qualityReport(stamp(100)).copy(observationBoundary = null))
        assertFalse(before.rejectedBarDetailTruncated)
        assertTrue(session.qualityReport(stamp(300)).rejectedBarDetailTruncated)
    }

    @Test fun `L1 a repeated minute needs one slot and the bound can only be lowered`() {
        val writer = FakeCommitOrRefuse().also { it.refuse = true }
        val session = OfflineMarketCollector(writer, CollectorLimits(maxRejectedBarSlots = 1)).active()
        session.feed("[${minuteBar(1, type = "u")},${minuteBar(1, "3", "u")}]", 60)
        assertFalse(session.snapshot().rejectedBarDetailTruncated)
        assertThrows(IllegalArgumentException::class.java) { CollectorLimits(maxRejectedBarSlots = 4_097) }
        assertThrows(IllegalArgumentException::class.java) { CollectorLimits(maxRejectedBarSlots = 0) }
    }

    @Test fun `L3 a state change ends the session without acknowledging or denying storage`() {
        val writer = FakeEvidenceWriter()
        val session = OfflineMarketCollector(writer).active()
        session.feed("market", 60)
        writer.stateChange = EvidenceWriteResult.StateChanged(0, 1)
        session.offer(input("market", 70)); session.offer(input("market", 80))
        val result = session.processNext()!!
        assertEquals(CollectorFrameDisposition.RECONCILIATION_REQUIRED, result.disposition)
        assertEquals(QualityReason.PERSISTENCE_RECONCILIATION_REQUIRED, result.reason); assertNull(result.firstSequence)
        assertEquals(CollectorState.FAILED, session.state); assertNull(session.processNext())
        val counters = session.snapshot().counters
        assertEquals(listOf(1L, 1L, 0L, 1L), listOf(counters.committedFrames, counters.reconciliationFrames,
            counters.rejectedFrames, counters.discardedFrames))
        assertEquals(1L, session.snapshot().nextSequence); session.assertBalanced()
        val report = session.qualityReport(stamp(80))
        assertEquals(DatasetQualityStatus.UNKNOWN, report.status); assertNull(report.persisted)
        assertEquals(1L, report.observed!!.rejectedFrames, "only the discarded input was refused")
    }

    /** Commits like [FakeEvidenceWriter] but classifies real bar text, so refused frames carry their minutes. */
    private class FakeCommitOrRefuse(override val config: DatasetAdapterConfig = iexConfig) : ValidatedEvidenceWriter {
        var refuse = false
        private fun events(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp, first: Long,
            session: IngestSessionId) = AlpacaDatasetParser(config).parse(DatasetInputFrame(text,
            List(if (text.startsWith("[")) text.split("{\"T\"").size - 1 else 1) {
                DatasetReceiptContext(IngestPosition(session, IngestSequence(first + it)), receivedAt, availableAt, it)
            })).map { (it as DatasetParseOutcome.Market).envelope }

        override fun sessionAvailability(session: IngestSessionId) = SessionAvailability.UNUSED
        override fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp) = FrameInspection(
            events(text, receivedAt, availableAt, 0, IngestSessionId("inspection")).map {
                InspectedElement.Market(it.instrument.providerSymbol.value, it.eventType, it.eventTime)
            })

        override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
            receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult =
            if (refuse) EvidenceWriteResult.Rejected(EvidenceRejection.UNRESOLVED_PARENT)
            else EvidenceWriteResult.Committed(events(text, receivedAt, availableAt, firstSequence.value, session).map {
                AcknowledgedReceipt(it.ingestPosition, it.instrument.providerSymbol.value, it.eventType, it.eventTime,
                    it.availableAt, AcknowledgedKind.NEW_BAR)
            })
    }
}
