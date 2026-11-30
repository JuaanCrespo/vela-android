package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.CollectorSessionRequest
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.7: a migration feasibility experiment on disposable copies only. It exists in test code: no application path
 * imports anything. An import copies a verified V1 snapshot into a new V2 dataset marked as imported. The marking is
 * permanent: nothing computed now can show that V1 times or the absence of evidence were genuine, so imported evidence
 * is never eligible for live use or learning.
 */
class V1ImportExperimentTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private val legacy = mutableListOf<HistoryRig>()

    @AfterEach fun close() { rigs.forEach { it.close() }; legacy.forEach { it.close() } }

    private fun source(): Pair<HistoryRig, SnapshotHistory> {
        val old = HistoryRig(temp, "source", durableDataset).also { legacy += it }
        old.original(17, "2.00", at = 1_100, session = "A")
        old.update(17, "3", at = 1_160, session = "B")
        old.write(quote(time = minuteText(17)), 1_165, "A")
        old.original(18, "2.5", at = 1_200, session = "B")
        return old to old.history().capture(request()).value()
    }

    private fun HistoryRig.history() = MarketHistoryRepository(open(durableDataset))

    /** Imports one verified snapshot: each session's receipts, then every revision in chain order. */
    private fun import(snapshot: SnapshotHistory, dataset: DurableDataset, stopAfter: Int = Int.MAX_VALUE) {
        var operations = 0
        fun commit(operation: DurableOperation) {
            if (operations++ >= stopAfter) throw SimulatedCrash()
            val outcome = dataset.commit(operation)
            assertTrue(outcome is CommitOutcome.Committed, "$outcome")
        }
        for ((session, receipts) in snapshot.evidence.groupBy { it.ingestPosition.session }.toSortedMap(compareBy { it.value })) {
            commit(DurableOperation(OperationKind.IMPORT, session,
                sessions = listOf(IngestSessionRegistration(session, receipts.first().source)),
                receipts = receipts.sortedBy { it.ingestPosition.sequence }))
        }
        commit(DurableOperation(OperationKind.IMPORT, null, revisions = snapshot.bars.sortedWith(
            compareBy({ it.identity.fingerprint.hex }, { it.revision.number }))))
    }

    /** The only proof of a complete copy: the same selection captured from the target equals the source, digest for digest. */
    private fun verified(source: SnapshotHistory, target: DurableRig): Boolean {
        val copy = target.repository().capture(request()) as? HistoryResult.Complete ?: return false
        return copy.value.snapshot.rawEvidenceDigest == source.snapshot.rawEvidenceDigest &&
            copy.value.snapshot.canonicalDigest == source.snapshot.canonicalDigest &&
            copy.value.snapshot.receiptCount == source.snapshot.receiptCount
    }

    @Test fun `a verified V1 snapshot imports exactly, stays marked and is never eligible`() {
        val (old, snapshot) = source()
        val before = old.dump()
        val bytes = Files.readAllBytes(old.file)
        val target = DurableRig(temp, "target").also { rigs += it }
        val dataset = target.create(DatasetOrigin.V1_IMPORT_EXPERIMENT)
        import(snapshot, dataset)
        assertTrue(verified(snapshot, target))
        val copy = target.repository().capture(request()).value()
        assertEquals(snapshot.evidence, copy.evidence, "original provenance, times and identities are preserved")
        assertEquals(SourceEligibility.REAL_PROVIDER_CANDIDATE, snapshot.sourceEligibility)
        assertEquals(SourceEligibility.EXCLUDED_FROM_REAL_LEARNING, copy.sourceEligibility)
        assertEquals(SourceEligibility.EXCLUDED_FROM_REAL_LEARNING,
            target.repository().load(copy.snapshot).value().sourceEligibility)
        assertEquals(DatasetOrigin.V1_IMPORT_EXPERIMENT, target.reference().origin)
        assertEquals(before, old.dump()); assertArrayEquals(bytes, Files.readAllBytes(old.file), "the source is untouched")
        val start = target.collector(dataset).start(CollectorSessionRequest(IngestSessionId("S9"), iexConfig.source,
            iexConfig.assetClass, listOf("SPY")), stamp(1_300))
        assertEquals(DurableStart.Refused(DurableStartRefusal.IMPORTED_DATASET), start)
        // A native dataset accepts no import.
        val native = DurableRig(temp, "native").also { rigs += it }
        val refused = native.create().commit(DurableOperation(OperationKind.IMPORT, IngestSessionId("A"),
            sessions = listOf(IngestSessionRegistration(IngestSessionId("A"), iexConfig.source)),
            receipts = snapshot.evidence.filter { it.ingestPosition.session.value == "A" }))
        assertTrue(refused is CommitOutcome.Refused, "$refused")
    }

    @Test fun `an interrupted import never verifies and is not resumed as complete`() {
        val (_, snapshot) = source()
        for (stop in 0..2) {
            val target = DurableRig(temp, "interrupted-$stop").also { rigs += it }
            val dataset = target.create(DatasetOrigin.V1_IMPORT_EXPERIMENT)
            assertThrows(SimulatedCrash::class.java) { import(snapshot, dataset, stop) }
            target.processDeath()
            assertEquals(DurableState.READY, target.open().status().state, "what was committed is intact")
            assertFalse(verified(snapshot, target), "after $stop operations the copy must not pass")
        }
        // A crash inside an import operation is reconciled like any other, and still does not verify.
        val target = DurableRig(temp, "interrupted-inside").also { rigs += it }
        val dataset = target.create(DatasetOrigin.V1_IMPORT_EXPERIMENT)
        dataset.probe = { if (it == CrashPoint.BEFORE_ANCHOR) throw SimulatedCrash() }
        assertThrows(SimulatedCrash::class.java) { import(snapshot, dataset) }
        target.processDeath()
        val owner = target.open()
        val report = owner.reconcile()
        assertEquals(ReconciliationOutcome.CONFIRMED_COMMITTED, report.outcome)
        assertEquals(ResolveOutcome.RESOLVED, owner.resolve(report))
        assertFalse(verified(snapshot, target))
    }

    @Test fun `V1 cannot show its times were genuine, so an altered source imports as untrusted evidence`() {
        val (old, genuine) = source()
        assertEquals(1, old.damage("raw_receipts",
            "UPDATE raw_receipts SET available_sec=available_sec+1 WHERE session_id='A' AND sequence=1"))
        // N7 on V1: the altered quote time passes the V1 checks.
        val altered = old.history().capture(request()).value()
        assertNotEquals(genuine.snapshot.rawEvidenceDigest, altered.snapshot.rawEvidenceDigest)
        val target = DurableRig(temp, "altered").also { rigs += it }
        import(altered, target.create(DatasetOrigin.V1_IMPORT_EXPERIMENT))
        assertTrue(verified(altered, target), "the copy is exact; exactness is not authenticity")
        assertEquals(SourceEligibility.EXCLUDED_FROM_REAL_LEARNING,
            target.repository().capture(request()).value().sourceEligibility)
    }
}
