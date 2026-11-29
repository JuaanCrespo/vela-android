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

/** Collector, validated writer and disposable file-backed SQLite JDBC databases. No network or Android database. */
class CollectorIngestionIntegrationTest {
    @TempDir lateinit var temp: Path
    private val dataset = DatasetId("3a5-collector-disposable")
    private val opened = mutableListOf<MarketDatasetStore>()
    private val subscription = """{"T":"subscription"}"""

    private class Rig(val sql: JdbcMarketConnection, val store: MarketDatasetStore, val writer: StoreBackedEvidenceWriter,
        val collector: OfflineMarketCollector)

    private fun rig(config: DatasetAdapterConfig = iexConfig, limits: CollectorLimits = CollectorLimits(),
        historyCapacity: Int = 4_096, file: String = "collector.db"): Rig {
        val sql = JdbcMarketConnection(temp.resolve(file))
        val store = MarketDatasetStore.open(sql, dataset).also { opened += it }
        val writer = StoreBackedEvidenceWriter(store, config, historyCapacity)
        return Rig(sql, store, writer, OfflineMarketCollector(writer, limits))
    }

    @AfterEach fun close() = opened.forEach { it.close() }

    private fun Rig.dump() = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }
    private fun Rig.water(session: String) = store.readHighWater(IngestSessionId(session))?.value
    private fun Rig.revisions() = sql.query("SELECT * FROM canonical_revisions ORDER BY logical_id,revision_number")

    @Test fun `complete lifecycle commits valid batches with contiguous sequences and a complete observed scope`() {
        val rig = rig()
        val session = rig.collector.active()
        listOf(input(minuteBar(0), 60), input(subscription, 61), input("[${quote()},${minuteBar(1)}]", 120),
            input(minuteBar(1, "3", "u"), 180)).forEach { assertEquals(CollectorOfferStatus.QUEUED, session.offer(it).status) }
        assertEquals(0L, rig.dump().getValue("raw_receipts").size.toLong(), "queued input is not persisted")
        val stop = session.stop(stamp(200))
        assertEquals(CollectorTransition.APPLIED, stop.transition)
        assertEquals(listOf(0L, null, 1L, 3L), stop.frames.map { it.firstSequence })
        assertEquals(CollectorState.STOPPED, session.state); assertEquals(3L, rig.water("S1"))
        assertEquals(4L, rig.sql.count("raw_receipts")); assertEquals(3L, rig.sql.count("canonical_revisions"))
        assertEquals(listOf("PROVISIONAL", "PROVISIONAL", "REVISED"),
            rig.sql.query("SELECT finality FROM canonical_revisions ORDER BY start_sec,revision_number").map { it["finality"] })
        assertTrue(rig.store.verifyIntegrity().valid)
        val report = session.qualityReport(stamp(200))
        assertEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, report.status)
        assertEquals(AcknowledgedEvidence(4, 2, 1, 0, 1, 3), report.persisted)
        assertEquals(3L, report.observed!!.dataFrames); assertEquals(3L, report.observed!!.committedFrames)
        assertEquals(1L, report.observed!!.controlFrames); assertEquals(0L, report.observed!!.rejectedFrames)
        assertEquals(SymbolCoverage("SPY", 2, stamp(0), stamp(60), emptyList()), report.coverage.single())
        assertEquals(iexConfig.source, report.source); assertEquals(IngestSessionId("S1"), report.sessionId)
        assertEquals(stamp(0), report.startedAt); assertEquals(stamp(200), report.endedAt)
        assertEquals(report, session.qualityReport(stamp(200)))
    }

    @Test fun `rejected frames leave no sequence hole never advance high water and stay visible`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        val before = rig.dump()
        val cases = listOf(
            "{" to QualityReason.UNREADABLE_FRAME,
            "[]" to QualityReason.UNREADABLE_FRAME,
            List(129) { "{}" }.joinToString(",", "[", "]") to QualityReason.FRAME_TOO_LARGE,
            quote().replace("}", ",\"c\":[\"R\"]}") to QualityReason.UNSUPPORTED_PROVIDER_FIELDS,
            minuteBar(1).replace("T00:01:00Z", " 00:01") to QualityReason.INVALID_TIMESTAMP,
            minuteBar(1).replace("T00:01:00Z", "T00:01:30Z") to QualityReason.INVALID_TIMESTAMP,
            """{"T":"b","S":"SPY"}""" to QualityReason.INVALID_FIELD,
            """{"T":"x"}""" to QualityReason.INVALID_FIELD,
            "[${minuteBar(1)},$subscription]" to QualityReason.MIXED_CONTROL_AND_MARKET,
            "[${minuteBar(1)},${minuteBar(1, symbol = "QQQ")}]" to QualityReason.SYMBOL_OUT_OF_SCOPE,
            "[${minuteBar(1)},{\"T\":\"x\"}]" to QualityReason.INVALID_FIELD,
        )
        cases.forEachIndexed { index, (text, reason) ->
            assertEquals(reason, session.feed(text, 70L + index).reason, "case $index")
        }
        assertEquals(before, rig.dump()); assertEquals(0L, rig.water("S1"))
        assertEquals(CollectorState.DEGRADED, session.state)
        val accepted = session.feed(minuteBar(1), 120)
        assertEquals(1L, accepted.firstSequence); assertEquals(1L, rig.water("S1"))
        val report = session.qualityReport(stamp(120))
        assertEquals(DatasetQualityStatus.DEGRADED, report.status)
        assertEquals(cases.size.toLong(), report.observed!!.rejectedFrames)
        assertEquals(1L, report.observed!!.unsupportedProviderFieldFrames); assertEquals(2L, report.observed!!.invalidTimestampFrames)
        assertEquals(2L, report.persisted!!.receipts)
        session.assertBalanced()
    }

    @Test fun `late availability before receipt is an invalid timestamp`() {
        val rig = rig()
        val session = rig.collector.active()
        assertEquals(QualityReason.INVALID_TIMESTAMP, session.feed(minuteBar(0), received = 90, available = 60).reason)
        assertEquals(0L, rig.sql.count("raw_receipts"))
    }

    @Test fun `sequential sessions keep separate high water and a correction continues across sessions`() {
        val rig = rig()
        val first = rig.collector.active()
        first.feed(minuteBar(0), 60); first.stop(stamp(70))
        val second = rig.collector.active(request("S2"), at = 80)
        val untouched = rig.dump()
        assertEquals(CollectorOfferStatus.NOT_COLLECTING, first.offer(input(minuteBar(1), 100)).status)
        assertTrue(first.drain().isEmpty()); assertEquals(untouched, rig.dump())
        assertEquals(0L, second.snapshot().counters.offered)
        assertEquals(0L, second.feed(minuteBar(0, "3", "u"), 120).firstSequence)
        assertEquals(0L, rig.water("S1")); assertEquals(0L, rig.water("S2"))
        assertEquals(2L, rig.sql.count("canonical_revisions")); assertTrue(rig.store.verifyIntegrity().valid)
        val report = second.qualityReport(stamp(120))
        assertEquals(AcknowledgedEvidence(1, 0, 1, 0, 0, 0), report.persisted)
        assertEquals(1L, first.qualityReport(stamp(120)).persisted!!.newBars)
    }

    @Test fun `interleaved sources on one store keep identities high water and reports separate`() {
        val sql = JdbcMarketConnection(temp.resolve("sources.db"))
        val store = MarketDatasetStore.open(sql, dataset).also { opened += it }
        val real = OfflineMarketCollector(StoreBackedEvidenceWriter(store, iexConfig)).active(request("REAL"))
        val synthetic = OfflineMarketCollector(StoreBackedEvidenceWriter(store, testConfig))
            .active(request("TEST", testConfig))
        for (minute in 0L..2L) {
            real.offer(input(minuteBar(minute), (minute + 1) * 60))
            synthetic.offer(input(minuteBar(minute, "3"), (minute + 1) * 60))
        }
        synthetic.processNext(); real.processNext(); synthetic.processNext(); synthetic.processNext(); real.drain()
        assertEquals(IngestSequence(2), store.readHighWater(IngestSessionId("REAL")))
        assertEquals(IngestSequence(2), store.readHighWater(IngestSessionId("TEST")))
        assertEquals(6L, sql.count("canonical_revisions"))
        assertEquals(listOf("REAL_PROVIDER" to "3", "SYNTHETIC" to "3"),
            sql.query("SELECT source_class,COUNT(*) AS amount FROM canonical_revisions GROUP BY source_class ORDER BY source_class")
                .map { it.getValue("source_class")!! to it.getValue("amount")!! })
        real.stop(stamp(300)); synthetic.stop(stamp(300))
        assertFalse(QualityLimitation.NON_REAL_SOURCE_EXCLUDED_FROM_REAL_LEARNING in real.qualityReport(stamp(300)).limitations)
        assertTrue(QualityLimitation.NON_REAL_SOURCE_EXCLUDED_FROM_REAL_LEARNING in synthetic.qualityReport(stamp(300)).limitations)
        assertTrue(store.verifyIntegrity().valid)
    }

    @Test fun `two symbols are covered independently`() {
        val rig = rig()
        val session = rig.collector.active(request(symbols = listOf("SPY", "QQQ")))
        session.feed("[${minuteBar(0)},${minuteBar(0, symbol = "QQQ")}]", 60)
        session.feed(minuteBar(2), 180); session.stop(stamp(190))
        val report = session.qualityReport(stamp(190))
        assertEquals(DatasetQualityStatus.PARTIAL, report.status)
        assertEquals(listOf("QQQ" to 0, "SPY" to 1), report.coverage.map { it.symbol to it.missing.size })
        assertEquals(listOf(GapCause.UNEXPLAINED), report.coverage.last().missing.single().causes)
    }

    @Test fun `duplicate late and redelivered input is diagnosed and committed revisions never change`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 100)
        // Same availability, earlier receipt clock: it would replace the committed representative.
        assertEquals(QualityReason.LATE_EVIDENCE_WOULD_REWRITE_COMMITTED,
            session.feed(minuteBar(0), received = 30, available = 100).reason)
        assertNotNull(session.feed(minuteBar(0), 110).firstSequence)
        session.feed(minuteBar(0, "3", "u"), 120)
        val committed = rig.revisions()
        assertEquals(QualityReason.AMBIGUOUS_REVISION_ORDER, session.feed(minuteBar(0, "2.5", "u"), 120).reason)
        assertEquals(QualityReason.ORIGINAL_REDELIVERED_AFTER_CORRECTION, session.feed(minuteBar(0), 130).reason)
        assertEquals(QualityReason.CONTRADICTORY_PROVIDER_CONTENT, session.feed(minuteBar(0, "2.5"), 140).reason)
        assertEquals(QualityReason.UNRESOLVED_PARENT, session.feed(minuteBar(1, "3", "u"), 150).reason)
        // Earlier than the committed availability of 120; refused input after that never moved it.
        assertEquals(QualityReason.AVAILABILITY_CLOCK_REGRESSION,
            session.feed(minuteBar(0, "2.5", "u"), received = 150, available = 110).reason)
        assertEquals(committed, rig.revisions()); assertEquals(2L, rig.water("S1"))
        val report = session.qualityReport(stamp(150))
        assertEquals(DatasetQualityStatus.DEGRADED, report.status)
        assertEquals(1L, report.persisted!!.duplicateBarReceipts); assertEquals(1L, report.persisted!!.lateUpdates)
        assertEquals(5L, report.observed!!.unresolvedRevisionFrames); assertEquals(1L, report.observed!!.clockRegressions)
        assertEquals(1L, report.observed!!.availabilityRegressions)
        assertTrue(rig.store.verifyIntegrity().valid)
    }

    @Test fun `V2 tied cross session order is reported and the committed revision is preserved`() {
        val rig = rig()
        val first = rig.collector.active(request("B"))
        first.feed(minuteBar(0), 60); first.stop(stamp(61))
        val committed = rig.revisions()
        val earlier = rig.collector.active(request("A"), at = 62)
        assertEquals(QualityReason.AMBIGUOUS_CROSS_SESSION_ORDER, earlier.feed(minuteBar(0), 60).reason)
        assertNull(rig.water("A")); assertEquals(committed, rig.revisions())
    }

    @Test fun `out of order original bars are accepted and noted without degrading quality`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(1), 120); session.feed(minuteBar(0), 130); session.stop(stamp(140))
        val report = session.qualityReport(stamp(140))
        assertEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, report.status)
        assertEquals(1L, report.observed!!.outOfOrderEvents)
        assertEquals(listOf(QualityIssueCount(QualityReason.OUT_OF_ORDER_EVENT, 1)), report.issues)
    }

    @Test fun `rejected correction explains the gap it was about`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        assertEquals(QualityReason.UNRESOLVED_PARENT, session.feed(minuteBar(1, "3", "u"), 120).reason)
        session.feed(minuteBar(2), 180); session.stop(stamp(190))
        val gap = session.qualityReport(stamp(190)).coverage.single().missing.single()
        assertEquals(1L, gap.minutes); assertEquals(listOf(GapCause.REJECTED_INPUT_FOR_INTERVAL), gap.causes)
    }

    @Test fun `queue overflow leaves a gap that is reported with a possible cause and nothing is invented`() {
        val rig = rig(limits = CollectorLimits(maxQueuedFrames = 1))
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        session.offer(input(subscription, 100))
        assertEquals(CollectorOfferStatus.OVERFLOW, session.offer(input(minuteBar(1), 120)).status)
        session.drain(); session.feed(minuteBar(2), 180); session.stop(stamp(190))
        assertEquals(2L, rig.sql.count("raw_receipts")); assertEquals(2L, rig.sql.count("canonical_revisions"))
        val report = session.qualityReport(stamp(190))
        assertEquals(DatasetQualityStatus.DEGRADED, report.status)
        assertEquals(listOf(GapCause.OVERFLOW_NEARBY), report.coverage.single().missing.single().causes)
    }

    @Test fun `bar history capacity refuses further bars explicitly`() {
        val rig = rig(historyCapacity = 1)
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        assertEquals(QualityReason.BAR_HISTORY_CAPACITY, session.feed(minuteBar(1), 120).reason)
        assertEquals(1L, rig.sql.count("raw_receipts"))
        assertEquals(1L, session.qualityReport(stamp(120)).observed!!.overflowFrames)
    }

    @Test fun `storage failure rolls back fails the session and a new session starts independently`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        val before = rig.dump()
        session.offer(input(minuteBar(1), 120)); session.offer(input(minuteBar(2), 180))
        rig.sql.failAfterSql = "INSERT INTO canonical_revisions"
        assertEquals(listOf(QualityReason.STORAGE_FAILURE), session.drain().map { it.reason })
        rig.sql.failAfterSql = null
        assertEquals(CollectorState.FAILED, session.state); assertEquals(before, rig.dump()); assertEquals(0L, rig.water("S1"))
        val failed = session.snapshot()
        assertEquals(1L, failed.counters.discardedFrames); assertEquals(1L, failed.nextSequence)
        val report = session.qualityReport(stamp(180))
        assertEquals(DatasetQualityStatus.DEGRADED, report.status); assertEquals(1L, report.persisted!!.receipts)
        val next = rig.collector.active(request("S2"), at = 200)
        assertEquals(0L, next.feed(minuteBar(1), 240).firstSequence)
        assertEquals(failed, session.snapshot()); assertTrue(rig.store.verifyIntegrity().valid)
    }

    @Test fun `busy database refuses the frame without a hole and the session continues`() {
        val rig = rig()
        rig.sql.execute("PRAGMA busy_timeout=0")
        val session = rig.collector.active()
        JdbcMarketConnection(temp.resolve("collector.db")).use { contender ->
            contender.execute("BEGIN IMMEDIATE")
            assertEquals(QualityReason.STORAGE_BUSY, session.feed(minuteBar(0), 60).reason)
            contender.execute("ROLLBACK")
        }
        assertEquals(CollectorState.DEGRADED, session.state)
        assertEquals(0L, session.feed(minuteBar(0), 61).firstSequence); assertEquals(0L, rig.water("S1"))
    }

    @Test fun `closed store ends with unknown quality instead of a false count`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        rig.store.close()
        assertEquals(QualityReason.PERSISTENCE_UNCONFIRMED, session.feed(minuteBar(1), 120).reason)
        assertEquals(CollectorState.FAILED, session.state)
        val report = session.qualityReport(stamp(120))
        assertEquals(DatasetQualityStatus.UNKNOWN, report.status); assertNull(report.persisted)
        assertEquals(DatasetQualityStatus.PARTIAL, session.qualityReport(stamp(60)).status)
        // The unconfirmed outcome blocks the collector whatever the store would now answer.
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
            rig.collector.start(request("S2"), stamp(130)))
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.STORAGE_UNAVAILABLE),
            OfflineMarketCollector(StoreBackedEvidenceWriter(rig.store, iexConfig)).start(request("S2"), stamp(130)))
    }

    @Test fun `reopen keeps durable evidence refuses used identities and fails closed without remembered history`() {
        val first = rig(file = "reopen.db")
        val original = first.collector.active()
        original.feed(minuteBar(0), 60); original.stop(stamp(70)); first.store.close()
        val second = rig(file = "reopen.db")
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.SESSION_ID_ALREADY_PERSISTED),
            second.collector.start(request(), stamp(80)))
        val session = second.collector.active(request("S2"), at = 80)
        val before = second.dump()
        assertEquals(QualityReason.UNRESOLVED_PARENT, session.feed(minuteBar(0, "3", "u"), 120).reason)
        assertEquals(QualityReason.HISTORY_NOT_PROVABLE, session.feed(minuteBar(0), 130).reason)
        assertEquals(before, second.dump()); assertNull(second.water("S2"))
        assertEquals(0L, session.feed(minuteBar(1), 180).firstSequence)
        assertEquals(0L, second.water("S1")); assertTrue(second.store.verifyIntegrity().valid)
    }

    @Test fun `a second writer on the same store cannot acknowledge a minute it never saw`() {
        val rig = rig()
        rig.collector.active().feed(minuteBar(0), 60)
        val other = OfflineMarketCollector(StoreBackedEvidenceWriter(rig.store, iexConfig)).active(request("OTHER"))
        val before = rig.dump()
        assertEquals(QualityReason.HISTORY_NOT_PROVABLE, other.feed(minuteBar(0), 120).reason)
        assertEquals(before, rig.dump())
    }

    @Test fun `later evidence stored by another writer blocks an earlier collector write without a gap`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        val original = event(minuteBar(0), receipt(0, 60, session = "S1"))
        assertTrue(OfflineDatasetBatchIngestor(iexConfig).ingest(rig.store,
            listOf(frame(minuteBar(0), receipt(0, 200, session = "DIRECT"))), listOf(original), stamp(200)).committed)
        val before = rig.dump()
        assertEquals(QualityReason.HISTORY_NOT_PROVABLE, session.feed(minuteBar(0, "3", "u"), 100).reason)
        assertEquals(before, rig.dump()); assertEquals(0L, rig.water("S1"))
        assertEquals(1L, session.snapshot().nextSequence); assertEquals(1L, session.snapshot().counters.rejectedFrames)
        assertEquals(1L, session.snapshot().counters.committedFrames); assertEquals(CollectorState.DEGRADED, session.state)
        assertEquals(DatasetQualityStatus.DEGRADED, session.qualityReport(stamp(200)).status)
    }

    @Test fun `legacy deferred evidence is reported to the collector and nothing is counted as stored`() {
        val rig = rig()
        legacyDeferredWrite(rig.store, emptyList(),
            listOf(event(minuteBar(0, "3", "u"), receipt(0, 120, session = "LEGACY"))), stamp(60))
        val before = rig.dump()
        val session = rig.collector.active()
        assertEquals(QualityReason.HISTORY_NOT_PROVABLE, session.feed(minuteBar(0), 60).reason)
        assertEquals(QualityReason.HISTORY_NOT_PROVABLE, session.feed(minuteBar(0), 200).reason)
        assertEquals(before, rig.dump()); assertNull(rig.water("S1"))
        val snapshot = session.snapshot()
        assertEquals(0L, snapshot.nextSequence); assertEquals(0L, snapshot.counters.committedFrames)
        assertEquals(0L, snapshot.counters.acceptedReceipts); assertEquals(2L, snapshot.counters.rejectedFrames)
        val report = session.qualityReport(stamp(200))
        assertEquals(0L, report.persisted!!.receipts); assertEquals(2L, report.observed!!.storageConflictFrames)
    }

    @Test fun `historical cutoff is unaffected by evidence that arrives later`() {
        val rig = rig()
        val session = rig.collector.active()
        session.feed(minuteBar(0), 60)
        session.connectionLost(stamp(90)); session.recover(stamp(100))
        session.feed(minuteBar(2), 180)
        val atSixty = session.qualityReport(stamp(60))
        val atEighteen = session.qualityReport(stamp(180))
        assertEquals(DatasetQualityStatus.PARTIAL, atSixty.status); assertEquals(1L, atSixty.persisted!!.receipts)
        assertEquals(listOf(GapCause.CONNECTION_INTERRUPTION_NEARBY), atEighteen.coverage.single().missing.single().causes)
        val captured = session.observationBoundary()
        session.feed(minuteBar(1), 240); session.feed(minuteBar(0, "3", "u"), 250); session.stop(stamp(260))
        assertEquals(atSixty, session.qualityReport(stamp(60), captured))
        assertEquals(atEighteen, session.qualityReport(stamp(180), captured))
        // While claimed times agree with the observed order, a later boundary differs only in its own position.
        fun content(report: DatasetQualityReport) = report.copy(observationBoundary = null)
        assertEquals(content(atSixty), content(session.qualityReport(stamp(60))))
        assertEquals(content(atEighteen), content(session.qualityReport(stamp(180))))
        val final = session.qualityReport(stamp(260))
        assertEquals(DatasetQualityStatus.DEGRADED, final.status, "recovery never erases the interruption")
        assertTrue(final.coverage.single().missing.isEmpty())
    }

    @Test fun `a multi element frame receives contiguous sequences atomically`() {
        val rig = rig()
        val session = rig.collector.active()
        val result = session.feed(List(64) { quote() }.joinToString(",", "[", "]"), 60)
        assertEquals(64, result.receipts); assertEquals(63L, rig.water("S1"))
    }
}
