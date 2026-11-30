package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.stamp
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.storage.IngestSessionRegistration
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Five guards whose removal the independent audit of 3.a.7 could detect only with probes of its own. Each test fails
 * without exactly the check it names. Every frame is a synthetic fixture.
 */
class DurableGuardRegressionTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun collect(rig: DurableRig, dataset: DurableDataset, session: String, minute: Long) {
        val collector = rig.collector(dataset)
        collector.begin(session, minute * 60 + 100)
        collector.store(rig, candle(minute), minute * 60 + 100)
        assertTrue(collector.stop(stamp(minute * 60 + 100)).recorded)
    }

    private fun session(id: String, number: Long = 0, kind: SessionEventKind = SessionEventKind.STARTED) =
        SessionEvent(IngestSessionId(id), number, kind, stamp(1_000), "x")

    private fun start(id: String) = DurableOperation(OperationKind.SESSION_START, IngestSessionId(id),
        sessions = listOf(IngestSessionRegistration(IngestSessionId(id),
            com.vela.android.lab.core.marketdataset.ingestion.iexConfig.source)), events = listOf(session(id)))

    /** A04: only the stored digest of a receipt is changed, so the ledger content still adds up. */
    @Test fun `a receipt whose stored envelope digest differs is refused by owners and readers`() {
        val rig = rig("envelope")
        collect(rig, rig.create(), "S1", 17)
        assertTrue(rig.repository().sessions() is HistoryResult.Complete)
        rig.processDeath()
        assertEquals(1, rig.damage("raw_receipts", "UPDATE raw_receipts SET envelope_fp='${"0".repeat(64)}'"))
        val read = rig.repository().sessions()
        assertTrue(read is HistoryResult.IntegrityFailure, "$read")
        assertEquals(DurableState.INTEGRITY_VIOLATION, rig.open().status().state)
    }

    /** A09: a reader that has seen a later reference does not accept an earlier genuine pair. */
    @Test fun `a reader refuses a history older than one it has seen`() {
        val rig = rig("went-back")
        collect(rig, rig.create(), "S1", 17)
        rig.processDeath()
        val database = Files.readAllBytes(rig.storage.file)
        val reference = Files.readAllBytes(rig.references.file)
        collect(rig, rig.open(), "S2", 18)
        val repository = rig.repository()
        assertTrue(repository.sessions() is HistoryResult.Complete)
        Files.write(rig.storage.file, database)
        Files.write(rig.references.file, reference)
        val read = repository.sessions()
        assertTrue(read is HistoryResult.IntegrityFailure, "$read")
    }

    /** A20: what an owner was collecting before an unknown outcome is not written into after it is resolved. */
    @Test fun `resolving does not resume the session that was being collected`() {
        val rig = rig("resume")
        val dataset = rig.create()
        assertTrue(dataset.commit(start("S1")) is CommitOutcome.Committed)
        val id = IngestSessionId("S1")
        fun checkpoint(number: Long) = dataset.commit(DurableOperation(OperationKind.SESSION_EVENT, id,
            events = listOf(session("S1", number, SessionEventKind.CHECKPOINT))))
        dataset.probe = { if (it == CrashPoint.AFTER_COMMIT) throw IllegalStateException("injected") }
        assertThrows(IllegalStateException::class.java) { checkpoint(1) }
        dataset.probe = null
        assertEquals(DurableState.UNRESOLVED_OPERATION, dataset.status().state)
        assertEquals(ResolveOutcome.RESOLVED, dataset.resolve(dataset.reconcile()))
        assertFalse(dataset.isCollecting(id))
        assertTrue(checkpoint(2) is CommitOutcome.Refused)
        assertEquals(DurableState.OPEN_SESSIONS, dataset.status().state)
    }

    /** A25: the commit protocol itself refuses a new session while a review is required. */
    @Test fun `nothing but recovery is committed while a review is required`() {
        val rig = rig("review-gate")
        val dataset = rig.create()
        assertTrue(dataset.requireReview(ReviewReason.PROCESSING_ABORTED, null))
        val outcome = dataset.commit(start("C"))
        assertTrue(outcome is CommitOutcome.Refused, "$outcome")
        assertEquals(0L, rig.count("ingest_sessions"))
    }

    /** A39: a delivery that contradicts a stored provider identity is refused as such, and ends nothing. */
    @Test fun `a stored provider conflict is refused as one`() {
        val rig = rig("conflict")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        fun trade(price: String) = """{"T":"t","S":"SPY","p":$price,"s":1,"i":9,"t":"1970-01-01T00:01:00Z"}"""
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.store(rig, trade("1"), 1_000).disposition)
        val conflicting = collector.store(rig, trade("2"), 1_001)
        assertEquals(CollectorFrameDisposition.REJECTED, conflicting.disposition)
        assertEquals(QualityReason.PROVIDER_ID_CONFLICT, conflicting.reason)
        assertEquals(IngestSessionId("S1"), collector.currentSession)
        assertEquals(1L, rig.count("raw_receipts"))
    }
}
