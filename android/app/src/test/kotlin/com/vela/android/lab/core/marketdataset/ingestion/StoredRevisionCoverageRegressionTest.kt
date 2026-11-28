package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.4 verification finding V4: the stored-revision coverage check had no regression. A revision appended
 * directly to the low-level store (finding V1) is structurally valid but unsupported by the evidence history;
 * ingestion must neither omit nor contradict it silently.
 */
class StoredRevisionCoverageRegressionTest {
    @TempDir lateinit var temp: Path
    private val ingest = OfflineDatasetBatchIngestor(iexConfig)
    private fun DatasetBatchResult.raw() = parsed.filterIsInstance<DatasetParseOutcome.Market>().map { it.envelope }
    private fun JdbcMarketConnection.dump() = MarketDatasetSchema.tables.keys.associateWith { query("SELECT * FROM $it") }

    private class Committed(val history: List<RawMarketEventEnvelope>, val original: CanonicalMarketBar, val head: CanonicalMarketBar)

    private fun originalAndCorrection(store: MarketDatasetStore): Committed {
        val a = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
        val b = ingest.ingest(store, listOf(frame(bar("u", "3"), receipt(1, 120))), a.raw(), stamp(120))
        assertTrue(a.committed && b.committed)
        return Committed(a.raw() + b.raw(), a.candidates.single(), b.candidates.last())
    }

    /** Revision 2 reverting to the original values, chained correctly but backed by no new receipt. */
    private fun appendUnsupported(store: MarketDatasetStore, committed: Committed): CanonicalMarketBar {
        val unsupported = committed.original.copy(receivedAt = stamp(180), availableAt = stamp(180),
            revision = BarRevision(2, committed.head.contentFingerprint))
        assertEquals(1, store.append(MarketAppendBatch(revisions = listOf(unsupported))).insertedRevisions)
        assertTrue(store.verifyIntegrity().valid)
        return unsupported
    }

    @Test fun `ingestion that omits an unsupported stored revision is refused and rolled back`() {
        val sql = JdbcMarketConnection(temp.resolve("omit.db"))
        MarketDatasetStore.open(sql, DatasetId("v4-omit")).use { store ->
            val committed = originalAndCorrection(store)
            val unsupported = appendUnsupported(store, committed)
            val before = sql.dump()
            // Equivalent to the canonical head: replay proposes only revisions 0 and 1 and omits stored revision 2.
            val result = ingest.ingest(store, listOf(frame(bar("u", "3"), receipt(2, 240))), committed.history, stamp(240))
            assertFalse(result.committed); assertNull(result.appendResult)
            assertEquals(MarketStorageError.HISTORY_INCOMPLETE, result.storageError)
            assertEquals(DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE, result.quarantine.single().reason)
            assertEquals(before, sql.dump())
            assertNull(store.readReceipt(receipt(2).position))
            assertEquals(IngestSequence(1), store.readHighWater(IngestSessionId("A")))
            assertEquals(unsupported, store.readRevision(unsupported.revisionIdentity))
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `ingestion that contradicts an unsupported stored revision is refused and rolled back`() {
        val sql = JdbcMarketConnection(temp.resolve("contradict.db"))
        MarketDatasetStore.open(sql, DatasetId("v4-contradict")).use { store ->
            val committed = originalAndCorrection(store)
            val unsupported = appendUnsupported(store, committed)
            val before = sql.dump()
            val result = ingest.ingest(store, listOf(frame(bar("u", "2.5"), receipt(2, 240))), committed.history, stamp(240))
            assertFalse(result.committed); assertEquals(MarketStorageError.REVISION_CONFLICT, result.storageError)
            assertEquals(before, sql.dump())
            assertEquals(unsupported, store.readRevision(unsupported.revisionIdentity))
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `collector writer refuses to continue a minute altered behind it and writes nothing`() {
        val sql = JdbcMarketConnection(temp.resolve("writer.db"))
        MarketDatasetStore.open(sql, DatasetId("v4-writer")).use { store ->
            val writer = StoreBackedEvidenceWriter(store, iexConfig)
            fun write(sequence: Long, text: String, at: Long) =
                writer.write(IngestSessionId("A"), IngestSequence(sequence), 0, text, stamp(at), stamp(at))
            assertTrue(write(0, bar(), 60) is EvidenceWriteResult.Committed)
            assertTrue(write(1, bar("u", "3"), 120) is EvidenceWriteResult.Committed)
            val a = event(bar(), receipt(0, 60)); val b = event(bar("u", "3"), receipt(1, 120))
            val canonical = MinuteBarCanonicalizer(iexConfig).canonicalize(listOf(a, b), stamp(120)).bars
            appendUnsupported(store, Committed(listOf(a, b), canonical.first(), canonical.last()))
            val before = sql.dump()
            val refused = write(2, bar("u", "3"), 240)
            assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.HISTORY_NOT_PROVABLE), refused)
            assertEquals(before, sql.dump())
        }
    }
}
