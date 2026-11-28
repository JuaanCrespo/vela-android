package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Datasets the 3.a.4 ingestor could already have written. Their rows are never rewritten or repaired; what they
 * cannot prove is reported deterministically and never acknowledged as valid history.
 */
class LegacyDeferredEvidenceTest {
    @TempDir lateinit var temp: Path
    private val dataset = DatasetId("3a5-r1-legacy")
    private val ingest = OfflineDatasetBatchIngestor(iexConfig)
    private lateinit var sql: JdbcMarketConnection
    private lateinit var store: MarketDatasetStore

    @BeforeEach fun open() {
        sql = JdbcMarketConnection(temp.resolve("legacy.db"))
        store = MarketDatasetStore.open(sql, dataset)
    }

    @AfterEach fun close() = store.close()

    private fun dump() = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }

    private fun refused(frames: List<DatasetInputFrame>, history: List<RawMarketEventEnvelope>, cutoff: Long,
        reason: DatasetIngestionReason): DatasetBatchResult {
        val before = dump()
        val result = ingest.ingest(store, frames, history, stamp(cutoff))
        assertFalse(result.committed); assertNull(result.appendResult)
        assertEquals(reason, result.quarantine.single().reason)
        assertEquals(before, dump())
        return result
    }

    @Test fun `legacy orphan update is retained and reported but never becomes a revision`() {
        val legacy = listOf(event(bar("u", "3"), receipt(0, 120)))
        assertTrue(legacyDeferredWrite(store, emptyList(), legacy, stamp(60)).isEmpty())
        // Storage integrity covers rows and chains only; it is not a canonical judgement of the history.
        assertTrue(store.verifyIntegrity().valid)
        val original = listOf(frame(bar(), receipt(1, 130)))
        refused(original, emptyList(), 130, DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE)
        val first = refused(original, legacy, 130, DatasetIngestionReason.REVISION_PARENT_UNRESOLVED)
        assertEquals(legacy.single().ingestPosition, first.quarantine.single().receipt)
        assertEquals(legacy.single().contentFingerprint, first.quarantine.single().frameFingerprint)
        assertEquals(first.quarantine, refused(original, legacy, 130, DatasetIngestionReason.REVISION_PARENT_UNRESOLVED).quarantine)
        // An earlier cutoff cannot slip an original in behind the stored correction.
        refused(listOf(frame(bar(), receipt(1, 60))), emptyList(), 60, DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE)
        assertEquals(0L, sql.count("canonical_revisions"))
    }

    @Test fun `legacy contradictory original cannot be accepted as canonical history`() {
        val legacy = listOf(event(), event(bar(close = "3"), receipt(1, 120)))
        val revision = legacyDeferredWrite(store, emptyList(), legacy, stamp(60)).single()
        val update = listOf(frame(bar("u", "2.5"), receipt(2, 180)))
        val covering = refused(update, legacy, 180, DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION)
        assertEquals(legacy.last().ingestPosition, covering.quarantine.single().receipt)
        refused(update, legacy.take(1), 180, DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE)
        refused(listOf(frame(bar("u", "2.5"), receipt(2, 90))), legacy.take(1), 90, DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE)
        // The original batch can no longer be replayed at its old cutoff: it carries a later receipt.
        refused(listOf(frame(bar()), frame(bar(close = "3"), receipt(1, 120))), emptyList(), 60,
            DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF)
        // The visible original alone stays an idempotent historical retry.
        val historical = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
        assertEquals(MarketAppendResult(0, 1, 0, 1), historical.appendResult)
        assertEquals(revision, store.readRevision(revision.revisionIdentity))
        assertEquals(2L, sql.count("raw_receipts")); assertEquals(1L, sql.count("canonical_revisions"))
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `legacy valid correction is completed only by an explicit covering replay`(crossSession: Boolean) {
        val context = receipt(if (crossSession) 0 else 1, 120, session = if (crossSession) "B" else "A")
        val legacy = listOf(event(), event(bar("u", "3"), context))
        val revision = legacyDeferredWrite(store, emptyList(), legacy, stamp(60)).single()
        val frames = listOf(frame(bar()), frame(bar("u", "3"), context))
        refused(frames, emptyList(), 60, DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF)
        val receipts = sql.query("SELECT * FROM raw_receipts"); val water = sql.query("SELECT * FROM session_high_water")
        val completed = ingest.ingest(store, frames, emptyList(), stamp(120))
        assertEquals(MarketAppendResult(0, 2, 1, 1), completed.appendResult)
        assertEquals(receipts, sql.query("SELECT * FROM raw_receipts")); assertEquals(water, sql.query("SELECT * FROM session_high_water"))
        assertEquals(revision, store.readRevision(revision.revisionIdentity))
        assertEquals(revision.contentFingerprint, completed.candidates.last().revision.previousRevisionFingerprint)
        assertTrue(store.verifyIntegrity().valid)
    }

    @Test fun `legacy later quote does not block bars`() {
        val legacy = listOf(event(quote(), receipt(0, 120)))
        legacyDeferredWrite(store, emptyList(), legacy, stamp(60))
        assertTrue(ingest.ingest(store, listOf(frame(bar(), receipt(1, 60))), emptyList(), stamp(60)).committed)
        assertTrue(store.verifyIntegrity().valid)
    }

    @Test fun `legacy rows and their diagnostics survive close and reopen unchanged`() {
        val legacy = listOf(event(), event(bar(close = "3"), receipt(1, 120)))
        legacyDeferredWrite(store, emptyList(), legacy, stamp(60))
        val before = dump()
        val update = listOf(frame(bar("u", "2.5"), receipt(2, 180)))
        val diagnostic = refused(update, legacy, 180, DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION).quarantine
        store.close()
        open()
        assertEquals(before, dump())
        assertEquals(diagnostic, refused(update, legacy, 180, DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION).quarantine)
    }
}
