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

/** Disposable host connection that injects one fault around the real store. */
internal class FaultingMarketConnection(val inner: JdbcMarketConnection) : MarketSqlConnection {
    /** The next transaction that inserted evidence commits, and then the caller receives an exception. */
    var loseAcknowledgement = false
    /** With a lost acknowledgement: nothing can be read afterwards until cleared. */
    var unreadableAfterLoss = false
    var failBeforeBegin = false
    var failAfterReceiptInsert = false
    /** With a failure inside the transaction: it rolls back and then nothing can be read. */
    var unreadableAfterRollback = false
    var unreadable = false
    private var inserted = false
    private var rollingBack = false

    override fun execute(sql: String, arguments: List<String?>) {
        check(!unreadable) { "injected unreadable storage" }
        inner.execute(sql, arguments)
        if (sql.startsWith("INSERT INTO raw_receipts") || sql.startsWith("INSERT INTO canonical_revisions")) inserted = true
        if (sql.startsWith("INSERT INTO raw_receipts") && failAfterReceiptInsert) {
            failAfterReceiptInsert = false
            rollingBack = true
            throw IllegalStateException("injected rollback")
        }
    }

    override fun query(sql: String, arguments: List<String?>): List<Map<String, String?>> {
        check(!unreadable) { "injected unreadable storage" }
        return inner.query(sql, arguments)
    }

    override fun <T> transaction(block: () -> T): T {
        check(!unreadable) { "injected unreadable storage" }
        if (failBeforeBegin) { failBeforeBegin = false; throw IllegalStateException("injected before begin") }
        inserted = false
        rollingBack = false
        val result = try { inner.transaction(block) } finally {
            if (rollingBack && unreadableAfterRollback) unreadable = true
        }
        if (inserted && loseAcknowledgement) {
            loseAcknowledgement = false
            if (unreadableAfterLoss) unreadable = true
            throw IllegalStateException("injected: committed, acknowledgement lost")
        }
        return result
    }

    override fun close() = inner.close()

    /** Every table, read straight from the file past every injected fault. */
    fun contents(): Map<String, List<Map<String, String?>>> =
        MarketDatasetSchema.tables.keys.associateWith { inner.query("SELECT * FROM $it ORDER BY rowid") }
    fun availabilities(): List<Long> = inner.query("SELECT available_sec FROM raw_receipts ORDER BY rowid")
        .map { it.getValue("available_sec")!!.toLong() }
}

/**
 * 3.a.6-R2, audit finding B5: after a write whose outcome is unknown, nothing more may be written by the same
 * collector or the same writer. Disposable databases, one injected fault, fixed times.
 */
class UnconfirmedPersistenceTest {
    @TempDir lateinit var temp: Path
    private val opened = mutableListOf<MarketDatasetStore>()

    private class Rig(val sql: FaultingMarketConnection, val store: MarketDatasetStore,
        val writer: StoreBackedEvidenceWriter, val collector: OfflineMarketCollector)

    private fun rig(): Rig {
        val sql = FaultingMarketConnection(JdbcMarketConnection(temp.resolve("b5-${opened.size}.db")))
        val store = MarketDatasetStore.open(sql, DatasetId("3a6-r2-persistence")).also { opened += it }
        val writer = StoreBackedEvidenceWriter(store, iexConfig)
        return Rig(sql, store, writer, OfflineMarketCollector(writer))
    }

    @AfterEach fun close() = opened.forEach { it.close() }

    /** Minute 0 is acknowledged at 60; minute 1, declaring 500, commits and its acknowledgement is lost. */
    private fun Rig.lostAcknowledgement(unreadable: Boolean = false): OfflineCollectorSession {
        val session = collector.active()
        assertEquals(CollectorFrameDisposition.COMMITTED, session.feed(minuteBar(0), 60).disposition)
        sql.loseAcknowledgement = true
        sql.unreadableAfterLoss = unreadable
        session.feed(minuteBar(1), 500)
        sql.unreadable = false
        assertEquals(CollectorState.FAILED, session.state)
        assertEquals(listOf(60L, 500L), sql.availabilities().takeLast(2), "the unacknowledged write committed")
        return session
    }

    /** Tries every way a collector offers to continue: a new session, activation and a delivery. */
    private fun continueWith(collector: OfflineMarketCollector, id: String, text: String, available: Long) {
        val start = collector.start(request(id), stamp(available))
        if (start is CollectorStart.Started) {
            start.session.activate(stamp(available))
            start.session.offer(input(text, available))
            start.session.drain()
        }
    }

    @Test fun `B5 reproduction the same collector writes nothing after a committed but unacknowledged write`() {
        val rig = rig()
        rig.lostAcknowledgement()
        val before = rig.sql.contents()
        continueWith(rig.collector, "S2", minuteBar(2), 120)
        assertEquals(before, rig.sql.contents())
    }

    @Test fun `B5 reproduction the same holds when the outcome cannot even be read back`() {
        val rig = rig()
        rig.lostAcknowledgement(unreadable = true)
        val before = rig.sql.contents()
        continueWith(rig.collector, "S2", minuteBar(2), 120)
        assertEquals(before, rig.sql.contents())
    }

    @Test fun `B5 reproduction a later and apparently valid time does not reopen the collector`() {
        val rig = rig()
        rig.lostAcknowledgement()
        val before = rig.sql.contents()
        continueWith(rig.collector, "S2", minuteBar(2), 900)
        assertEquals(before, rig.sql.contents())
    }

    @Test fun `B5 reproduction another collector sharing the affected writer writes nothing`() {
        val rig = rig()
        rig.lostAcknowledgement()
        val before = rig.sql.contents()
        continueWith(OfflineMarketCollector(rig.writer), "S3", minuteBar(2), 900)
        assertEquals(before, rig.sql.contents())
    }

    @Test fun `B5 reproduction a direct call to the affected writer writes nothing`() {
        val rig = rig()
        rig.lostAcknowledgement()
        val before = rig.sql.contents()
        rig.writer.write(IngestSessionId("S1"), IngestSequence(2), 9, minuteBar(4), stamp(900), stamp(900))
        rig.writer.write(IngestSessionId("S9"), IngestSequence(0), 0, minuteBar(5), stamp(901), stamp(901))
        rig.writer.write(IngestSessionId("S9"), IngestSequence(0), 0, quote(), stamp(902), stamp(902))
        assertEquals(before, rig.sql.contents())
    }

    @Test fun `B5 reproduction a revision only commit with a lost acknowledgement is never reported rolled back`() {
        val rig = rig()
        // Receipts stored without their revision; the write then inserts only the revision.
        legacyDeferredWrite(rig.store, emptyList(), listOf(event(minuteBar(0), receipt(0, 120, session = "S1"))), stamp(60))
        rig.sql.loseAcknowledgement = true
        val result = rig.writer.write(IngestSessionId("S1"), IngestSequence(0), 0, minuteBar(0), stamp(120), stamp(120))
        assertEquals(1, rig.sql.contents().getValue("canonical_revisions").size, "the revision committed")
        if (result is EvidenceWriteResult.Rejected) assertEquals(EvidenceRejection.PERSISTENCE_UNCONFIRMED, result.rejection)
    }

    @Test fun `B5 reproduction an unconfirmed frame is not counted as refused`() {
        val rig = rig()
        val session = rig.lostAcknowledgement()
        assertEquals(0L, session.snapshot().counters.rejectedFrames)
        assertEquals(1L, session.snapshot().counters.committedFrames)
    }

    // ---- The failure matrix, at writer level ----

    private fun Rig.write(session: String, sequence: Long, text: String, at: Long) =
        writer.write(IngestSessionId(session), IngestSequence(sequence), 0, text, stamp(at), stamp(at))

    private fun Rig.assertBlocked() {
        val before = sql.contents()
        for (attempt in listOf(write("S1", 0, minuteBar(0), 60), write("S1", 5, minuteBar(6), 900),
            write("NEW", 0, quote(), 901), write("NEW", 0, "{", 902))) {
            assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.RECONCILIATION_PENDING), attempt)
            assertEquals(PersistenceOutcome.CONFIRMED_ROLLBACK_OR_REJECTION, attempt.outcome)
        }
        assertEquals(SessionAvailability.RECONCILIATION_REQUIRED, writer.sessionAvailability(IngestSessionId("UNUSED")))
        assertEquals(SessionAvailability.RECONCILIATION_REQUIRED, writer.sessionAvailability(IngestSessionId("S1")))
        assertEquals(before, sql.contents(), "a blocked writer changed storage")
    }

    private fun Rig.assertUsable(sequence: Long = 0, session: String = "NEXT", at: Long = 900) {
        assertEquals(SessionAvailability.UNUSED, writer.sessionAvailability(IngestSessionId(session)))
        assertEquals(PersistenceOutcome.CONFIRMED_COMMIT, write(session, sequence, minuteBar(8), at).outcome)
    }

    @Test fun `matrix an acknowledged write is a confirmed commit`() {
        val rig = rig()
        val result = rig.write("S1", 0, minuteBar(0), 60)
        assertTrue(result is EvidenceWriteResult.Committed); assertEquals(PersistenceOutcome.CONFIRMED_COMMIT, result.outcome)
        rig.assertUsable()
    }

    @Test fun `matrix a failure before the transaction begins is confirmed and leaves the writer usable`() {
        val rig = rig()
        rig.write("S1", 0, minuteBar(0), 60)
        val before = rig.sql.contents()
        rig.sql.failBeforeBegin = true
        val result = rig.write("S1", 1, minuteBar(1), 120)
        assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.STORAGE_FAILURE), result)
        assertEquals(PersistenceOutcome.CONFIRMED_ROLLBACK_OR_REJECTION, result.outcome)
        assertEquals(before, rig.sql.contents())
        rig.assertUsable()
    }

    @Test fun `matrix a confirmed rollback preserves committed state and leaves the writer usable`() {
        val rig = rig()
        rig.write("S1", 0, minuteBar(0), 60)
        val before = rig.sql.contents()
        rig.sql.failAfterReceiptInsert = true
        assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.STORAGE_FAILURE), rig.write("S1", 1, minuteBar(1), 120))
        assertEquals(before, rig.sql.contents())
        // The same session continues at the sequence the rolled back write did not take.
        assertEquals(PersistenceOutcome.CONFIRMED_COMMIT, rig.write("S1", 1, minuteBar(1), 120).outcome)
    }

    @Test fun `matrix a rollback that cannot be verified is unknown and blocks`() {
        val rig = rig()
        rig.write("S1", 0, minuteBar(0), 60)
        rig.sql.failAfterReceiptInsert = true; rig.sql.unreadableAfterRollback = true
        val result = rig.write("S1", 1, minuteBar(1), 120)
        rig.sql.unreadable = false
        assertEquals(EvidenceWriteResult.Unconfirmed, result)
        assertEquals(PersistenceOutcome.UNKNOWN_PERSISTENCE_OUTCOME, result.outcome)
        assertEquals(1, rig.sql.availabilities().size, "nothing was in fact stored, but that could not be shown")
        rig.assertBlocked()
    }

    @Test fun `matrix an unexpected failure inside ingestion is unknown and blocks`() {
        val rig = rig()
        rig.write("S1", 0, minuteBar(0), 60)
        // No public input makes ingestion throw, so the fault is injected by removing the ingestor's configuration.
        val ingestor = StoreBackedEvidenceWriter::class.java.getDeclaredField("ingestor")
            .apply { isAccessible = true }.get(rig.writer)
        OfflineDatasetBatchIngestor::class.java.getDeclaredField("config").apply { isAccessible = true }.set(ingestor, null)
        val result = rig.write("S1", 1, minuteBar(1), 120)
        assertEquals(EvidenceWriteResult.Unconfirmed, result)
        assertEquals(PersistenceOutcome.UNKNOWN_PERSISTENCE_OUTCOME, result.outcome)
        rig.assertBlocked()
    }

    @Test fun `matrix a commit with a lost acknowledgement is unknown and blocks`() {
        for (unreadable in listOf(false, true)) {
            val rig = rig()
            rig.write("S1", 0, minuteBar(0), 60)
            rig.sql.loseAcknowledgement = true; rig.sql.unreadableAfterLoss = unreadable
            assertEquals(EvidenceWriteResult.Unconfirmed, rig.write("S1", 1, minuteBar(1), 500), "unreadable=$unreadable")
            rig.sql.unreadable = false
            assertEquals(listOf(60L, 500L), rig.sql.availabilities())
            // The stored receipt and its revision stay exactly as committed; asking again changes nothing.
            rig.assertBlocked()
            assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.RECONCILIATION_PENDING),
                rig.write("S1", 1, minuteBar(1), 500))
            assertEquals(2, rig.sql.contents().getValue("canonical_revisions").size)
        }
    }

    @Test fun `matrix a commit that fails at COMMIT is unknown even when it reports a busy database`() {
        val rig = rig()
        rig.write("S1", 0, minuteBar(0), 60)
        rig.sql.execute("PRAGMA busy_timeout=0")
        JdbcMarketConnection(temp.resolve("b5-0.db")).use { reader ->
            // A held read lock lets every statement run and makes COMMIT itself fail.
            reader.connection.createStatement().use { it.execute("BEGIN") }
            reader.query("SELECT COUNT(*) AS amount FROM raw_receipts")
            assertEquals(EvidenceWriteResult.Unconfirmed, rig.write("S1", 1, minuteBar(1), 120))
            reader.connection.createStatement().use { it.execute("ROLLBACK") }
        }
        rig.assertBlocked()
    }

    @Test fun `matrix a busy database before the transaction runs is a confirmed refusal`() {
        val rig = rig()
        rig.sql.execute("PRAGMA busy_timeout=0")
        JdbcMarketConnection(temp.resolve("b5-0.db")).use { contender ->
            contender.execute("BEGIN IMMEDIATE")
            assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.STORAGE_BUSY), rig.write("S1", 0, minuteBar(0), 60))
            contender.execute("ROLLBACK")
        }
        rig.assertUsable()
    }

    @Test fun `matrix a state change blocks while an identical retry that stored nothing does not`() {
        val rig = rig()
        rig.write("S1", 0, minuteBar(0), 60)
        val retry = rig.write("S1", 0, minuteBar(0), 60)
        assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.IDENTICAL_RECEIPT_RETRY), retry)
        assertEquals(PersistenceOutcome.CONFIRMED_ROLLBACK_OR_REJECTION, retry.outcome)
        rig.assertUsable()
        legacyDeferredWrite(rig.store, emptyList(), listOf(event(minuteBar(3), receipt(0, 1_000, session = "L"))), stamp(999))
        val change = rig.write("L", 0, minuteBar(3), 1_000)
        assertEquals(EvidenceWriteResult.StateChanged(0, 1), change)
        assertEquals(PersistenceOutcome.CONFIRMED_STATE_CHANGE, change.outcome)
        rig.assertBlocked()
    }

    // ---- The collector's own barrier, with a writer that never blocks itself ----

    private val uncertain = listOf<Pair<String, (FakeEvidenceWriter) -> Unit>>(
        "unconfirmed result" to { it.rejection = EvidenceRejection.PERSISTENCE_UNCONFIRMED },
        "writer exception" to { it.failWrite = true },
        "mismatched acknowledgement" to { it.acknowledgementShift = 3 },
        "state change" to { it.stateChange = EvidenceWriteResult.StateChanged(1, 0) },
        "blocked writer" to { it.rejection = EvidenceRejection.RECONCILIATION_PENDING },
    )

    @Test fun `the collector barrier outlives the session and refuses every restart by itself`() {
        for ((name, inject) in uncertain) {
            val writer = FakeEvidenceWriter()
            val collector = OfflineMarketCollector(writer)
            val session = collector.active()
            session.feed("market", 60)
            assertNull(collector.reconciliationBarrier)
            inject(writer)
            session.offer(input("market", 70)); session.offer(input("market", 80))
            session.processNext()
            writer.rejection = null; writer.failWrite = false; writer.acknowledgementShift = 0; writer.stateChange = null
            val barrier = collector.reconciliationBarrier
            assertNotNull(barrier, name); assertEquals(IngestSessionId("S1"), barrier!!.sessionId)
            assertEquals(barrier, session.reconciliationBarrier); assertEquals(barrier, session.snapshot().reconciliationBarrier)
            assertEquals(CollectorState.FAILED, session.state, name)
            // Obsolete callbacks and a safe stop change nothing.
            session.activate(stamp(90)); session.recover(stamp(91)); session.connectionLost(stamp(92))
            session.requestStop(stamp(93)); session.completeStop(stamp(94)); session.interrupt(stamp(95))
            assertEquals(CollectorTransition.REJECTED_INVALID_STATE, session.stop(stamp(96)).transition)
            assertEquals(CollectorOfferStatus.NOT_COLLECTING, session.offer(input("market", 97)).status)
            assertNull(session.processNext()); assertTrue(session.drain().isEmpty())
            assertEquals(barrier, collector.reconciliationBarrier, name)
            for (id in listOf("S2", "S3", "S1")) {
                assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
                    collector.start(request(id), stamp(10_000)), "$name $id")
            }
            assertEquals(1, collector.sessions.size)
            session.assertBalanced()
        }
    }

    @Test fun `an error escaping the writer still raises the barrier`() {
        val writer = object : ValidatedEvidenceWriter by FakeEvidenceWriter() {
            override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
                receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult = throw AssertionError("injected")
        }
        val collector = OfflineMarketCollector(writer)
        val session = collector.active()
        session.offer(input("market", 60))
        assertThrows(AssertionError::class.java) { session.processNext() }
        assertEquals(CollectorState.FAILED, session.state)
        assertEquals(1L, session.snapshot().counters.unconfirmedFrames); session.assertBalanced()
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
            collector.start(request("S2"), stamp(70)))
    }

    @Test fun `unknown outcomes are neither counted as committed nor as rejected`() {
        val rig = rig()
        val session = rig.lostAcknowledgement()
        val counters = session.snapshot().counters
        assertEquals(listOf(1L, 0L, 1L, 1L, 0L), listOf(counters.committedFrames, counters.rejectedFrames,
            counters.unconfirmedFrames, counters.acceptedReceipts, counters.reconciliationFrames))
        assertEquals(1L, session.snapshot().nextSequence); assertEquals(stamp(60), session.committedAvailability)
        val report = session.currentQualityReport()
        assertEquals(DatasetQualityStatus.UNKNOWN, report.status); assertNull(report.persisted)
        assertEquals(listOf(1L, 0L, 1L), listOf(report.observed!!.committedFrames, report.observed!!.rejectedFrames,
            report.observed!!.unconfirmedFrames))
        // Between the two declared times the unknown delivery is never left out.
        for (cutoff in listOf(500L, 10_000L)) {
            assertEquals(DatasetQualityStatus.UNKNOWN, session.qualityReport(stamp(cutoff)).status)
        }
        session.assertBalanced()
    }

    // ---- A writer shared by two collectors ----

    @Test fun `a session of another collector sharing the writer fails closed at its next write`() {
        val rig = rig()
        val other = OfflineMarketCollector(rig.writer)
        val bystander = other.active(request("B1"))
        bystander.feed(minuteBar(7), 40)
        rig.lostAcknowledgement()
        val before = rig.sql.contents()
        val refused = bystander.feed(minuteBar(8), 900)
        assertEquals(CollectorFrameDisposition.REJECTED, refused.disposition)
        assertEquals(QualityReason.RECONCILIATION_PENDING, refused.reason)
        assertEquals(CollectorState.FAILED, bystander.state)
        assertEquals(QualityReason.RECONCILIATION_PENDING, other.reconciliationBarrier!!.reason)
        assertEquals(DatasetQualityStatus.UNKNOWN, bystander.currentQualityReport().status)
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
            other.start(request("B2"), stamp(901)))
        assertEquals(before, rig.sql.contents())
    }

    @Test fun `a session ending while the shared writer is blocked never reads healthy`() {
        val rig = rig()
        val other = OfflineMarketCollector(rig.writer)
        val bystander = other.active(request("B1"))
        bystander.feed(minuteBar(7), 40)
        val captured = bystander.observationBoundary()
        val earlier = bystander.currentQualityReport(captured)
        rig.lostAcknowledgement()
        assertEquals(CollectorTransition.APPLIED, bystander.stop(stamp(600)).transition)
        val report = bystander.currentQualityReport()
        assertEquals(DatasetQualityStatus.UNKNOWN, report.status)
        assertTrue(report.issues.any { it.reason == QualityReason.RECONCILIATION_PENDING }, "${report.issues}")
        assertEquals(earlier, bystander.currentQualityReport(captured), "a captured report never changes")
        assertEquals(QualityReason.RECONCILIATION_PENDING, other.reconciliationBarrier!!.reason)
    }

    @Test fun `a session that ended before the writer was blocked keeps its report`() {
        val rig = rig()
        val other = OfflineMarketCollector(rig.writer)
        val finished = other.active(request("B1"))
        finished.feed(minuteBar(7), 40); finished.stop(stamp(41))
        val earlier = finished.currentQualityReport()
        rig.lostAcknowledgement()
        assertEquals(earlier, finished.currentQualityReport())
        assertEquals(DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE, earlier.status)
        assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
            other.start(request("B2"), stamp(900)))
    }
}
