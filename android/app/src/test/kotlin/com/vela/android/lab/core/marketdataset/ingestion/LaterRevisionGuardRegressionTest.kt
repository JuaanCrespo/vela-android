package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.5 audit finding L4. Validated writes never leave a revision later than every receipt of its minute, so the
 * later-receipt check normally hides the later-revision check. Only a low-level append can create that state; then
 * the later-revision check alone must refuse a new earlier receipt.
 */
class LaterRevisionGuardRegressionTest {
    @TempDir lateinit var temp: Path

    @Test fun `a later revision with no later receipt still refuses a new earlier receipt`() {
        val sql = JdbcMarketConnection(temp.resolve("later-revision.db"))
        MarketDatasetStore.open(sql, DatasetId("3a6-l4")).use { store ->
            val ingest = OfflineDatasetBatchIngestor(iexConfig)
            val first = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
            assertTrue(first.committed)
            val original = first.candidates.single()
            val unsupported = original.copy(receivedAt = stamp(180), availableAt = stamp(180),
                close = ExactMarketDecimal.parse("3"), revision = BarRevision(1, original.contentFingerprint))
            assertEquals(1, store.append(MarketAppendBatch(revisions = listOf(unsupported))).insertedRevisions)
            // No receipt of the minute is later than the cutoff, so the later-receipt check cannot be what refuses.
            assertEquals(0, sql.query("SELECT sequence FROM raw_receipts WHERE available_sec>100").size)
            val before = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }
            // A duplicate of the original replays to revision 0 only: no replay or revision conflict can refuse it.
            val history = listOf((first.parsed.single() as DatasetParseOutcome.Market).envelope)
            val result = ingest.ingest(store, listOf(frame(bar(), receipt(1, 100))), history, stamp(100))
            assertFalse(result.committed)
            assertEquals(MarketStorageError.HISTORY_INCOMPLETE, result.storageError)
            assertEquals(before, MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") })
            assertEquals(IngestSequence(0), store.readHighWater(IngestSessionId("A")))
        }
    }
}
