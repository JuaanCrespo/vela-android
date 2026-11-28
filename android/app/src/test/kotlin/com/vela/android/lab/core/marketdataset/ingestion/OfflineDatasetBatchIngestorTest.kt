package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OfflineDatasetBatchIngestorTest {
    @TempDir lateinit var temp: Path
    private val dataset = DatasetId("3a4-disposable-offline")
    private val ingestor = OfflineDatasetBatchIngestor(iexConfig)
    private fun store(name: String = "market.db") = MarketDatasetStore.open(JdbcMarketConnection(temp.resolve(name)), dataset)
    @Test fun `persist q t b u raw exact revisions lineage and high water then reopen`() {
        val q = frame(quote(), receipt())
        val t = frame("""{"T":"t","S":"SPY","p":1.00,"s":1,"i":7,"t":"1970-01-01T00:00:00Z"}""", receipt(1))
        val b = frame(bar(), receipt(2)); val u = frame(bar("u", "3.00"), receipt(3, 300))
        val result = store().use { s ->
            val r = ingestor.ingest(s, listOf(u, t, b, q), emptyList(), stamp(300))
            assertTrue(r.committed); assertEquals(MarketAppendResult(4, 0, 2, 0), r.appendResult)
            assertEquals(IngestSequence(3), s.readHighWater(IngestSessionId("A")))
            r.parsed.filterIsInstance<DatasetParseOutcome.Market>().forEach { assertEquals(it.envelope, s.readReceipt(it.envelope.ingestPosition)) }
            r.candidates.forEach { assertEquals(it, s.readRevision(it.revisionIdentity)) }
            assertTrue(s.verifyIntegrity().valid); r
        }
        store().use { s ->
            result.parsed.filterIsInstance<DatasetParseOutcome.Market>().forEach { assertEquals(it.envelope, s.readReceipt(it.envelope.ingestPosition)) }
            result.candidates.forEach { assertEquals(it, s.readRevision(it.revisionIdentity)) }
            val again = ingestor.ingest(s, listOf(q, t, b, u), emptyList(), stamp(300))
            assertEquals(MarketAppendResult(0, 4, 0, 2), again.appendResult)
            assertEquals(result.candidates, again.candidates); assertTrue(s.verifyIntegrity().valid)
        }
    }
    @Test fun `explicit durable history preserves correction parent across batches`() = store().use { s ->
        val first = ingestor.ingest(s, listOf(frame(bar())), emptyList(), stamp(60))
        val history = first.parsed.filterIsInstance<DatasetParseOutcome.Market>().map { it.envelope }
        val second = ingestor.ingest(s, listOf(frame(bar("u", "3"), receipt(1, 300))), history, stamp(300))
        assertEquals(MarketAppendResult(1, 0, 1, 1), second.appendResult)
        assertEquals(first.candidates.single(), second.candidates.first())
        assertEquals(first.candidates.single().contentFingerprint, second.candidates.last().revision.previousRevisionFingerprint)
        assertTrue(s.verifyIntegrity().valid)
    }
    /** 3.a.5-R1 supersedes the deferred write: a receipt later than the cutoff is refused, not stored for later. */
    @Test fun `later correction does not leak into earlier cutoff and raw is retained`() = store().use { s ->
        val later = frame(bar("u", "3"), receipt(1, 300))
        val refused = ingestor.ingest(s, listOf(frame(bar()), later), emptyList(), stamp(180))
        assertFalse(refused.committed); assertEquals(DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF, refused.quarantine.single().reason)
        assertNull(s.readReceipt(receipt().position)); assertNull(s.readHighWater(IngestSessionId("A")))
        val first = ingestor.ingest(s, listOf(frame(bar())), emptyList(), stamp(180))
        val second = ingestor.ingest(s, listOf(later), first.parsed.filterIsInstance<DatasetParseOutcome.Market>().map { it.envelope },
            stamp(300))
        assertEquals(MarketAppendResult(1, 0, 1, 1), second.appendResult)
        val correction = (second.parsed.single() as DatasetParseOutcome.Market).envelope
        val historical = ingestor.ingest(s, listOf(frame(bar())), listOf(correction), stamp(180))
        assertEquals(1, historical.deferred); assertEquals(first.candidates, historical.candidates)
        assertEquals(MarketAppendResult(0, 1, 0, 1), historical.appendResult)
        assertEquals(correction, s.readReceipt(receipt(1).position))
    }
    @Test fun `different duplicate receipt positions persist without doubling canonical volume`() = store().use { s ->
        val r = ingestor.ingest(s, listOf(frame(bar()), frame(bar(), receipt(1, 120))), emptyList(), stamp(120))
        assertEquals(MarketAppendResult(2, 0, 1, 0), r.appendResult)
        assertNotEquals(s.readReceipt(receipt().position)!!.receiptIdentity, s.readReceipt(receipt(1).position)!!.receiptIdentity)
        assertEquals("10", r.candidates.single().volume.toString())
    }
    @Test fun `exact same position replay is acknowledged by append retry counts`() = store().use { s ->
        val f = frame(bar()); val r = ingestor.ingest(s, listOf(f, f), emptyList(), stamp(60))
        assertEquals(MarketAppendResult(1, 1, 1, 0), r.appendResult)
    }
    @Test fun `injected intermediate SQL failure rolls back raw registration revisions lineage high water`() {
        val sql = JdbcMarketConnection(temp.resolve("rollback.db"))
        MarketDatasetStore.open(sql, dataset).use { s ->
            sql.failAfterSql = "INSERT INTO canonical_revisions"
            val r = ingestor.ingest(s, listOf(frame(bar())), emptyList(), stamp(60))
            assertFalse(r.committed); assertEquals(MarketStorageError.SQL_FAILURE, r.storageError)
            listOf("ingest_sessions", "session_high_water", "raw_receipts", "canonical_revisions", "bar_lineage", "bar_quality_flags").forEach { assertEquals(0L, sql.count(it)) }
            assertNull(s.readHighWater(IngestSessionId("A"))); assertTrue(s.verifyIntegrity().valid)
        }
        store("rollback.db").use { assertTrue(it.verifyIntegrity().valid); assertNull(it.readHighWater(IngestSessionId("A"))) }
    }
    @Test fun `sequence gap storage rejection rolls back earlier accepted receipt in batch`() = store().use { s ->
        val r = ingestor.ingest(s, listOf(frame(quote()), frame(quote(), receipt(2))), emptyList(), stamp(60))
        assertFalse(r.committed); assertEquals(MarketStorageError.SEQUENCE_GAP, r.storageError)
        assertNull(s.readReceipt(receipt().position)); assertNull(s.readHighWater(IngestSessionId("A"))); assertTrue(s.verifyIntegrity().valid)
    }
    @Test fun `quarantine aborts whole batch not an invisible sequence hole`() = store().use { s ->
        val r = ingestor.ingest(s, listOf(frame(quote()), frame("{", receipt(1))), emptyList(), stamp(60))
        assertFalse(r.committed); assertEquals(2, r.parsed.size); assertEquals(DatasetIngestionReason.MALFORMED_JSON, r.quarantine.single().reason)
        assertNull(s.readReceipt(receipt().position)); assertNull(s.readHighWater(IngestSessionId("A")))
    }
    @Test fun `control classification is returned but does not silently consume ingest positions`() = store().use { s ->
        val r = ingestor.ingest(s, listOf(frame("""{"T":"success","msg":"connected"}"""), frame(bar(), receipt(1))), emptyList(), stamp(60))
        assertFalse(r.committed); assertEquals(DatasetIngestionReason.NON_MARKET_BATCH, r.quarantine.single().reason)
        assertTrue(r.parsed.first() is DatasetParseOutcome.Control); assertNull(s.readHighWater(IngestSessionId("A")))
    }
    @Test fun `oversized batch frame text history or message count produces explicit overflow no writes`() = store().use { s ->
        val f = frame(quote())
        val cases = listOf(List(129) { f } to emptyList(),
            listOf(frame(" ".repeat(MAX_BATCH_CHARS + 1))) to emptyList(),
            listOf(f) to List(513) { event() },
            listOf(DatasetInputFrame("[]", List(129) { receipt(it.toLong()) })) to emptyList())
        for ((frames, history) in cases) {
            val r = ingestor.ingest(s, frames, history, stamp(60))
            assertFalse(r.committed); assertEquals(DatasetIngestionReason.LIMIT_EXCEEDED, r.quarantine.single().reason)
        }
        assertNull(s.readHighWater(IngestSessionId("A")))
    }
    @Test fun `invented prior history cannot authorize lineage`() = store().use { s ->
        val r = ingestor.ingest(s, listOf(frame(bar("u", "3"), receipt(1, 300))), listOf(event()), stamp(300))
        assertFalse(r.committed); assertEquals(DatasetIngestionReason.HISTORY_NOT_PERSISTED, r.quarantine.single().reason)
        assertNull(s.readHighWater(IngestSessionId("A")))
    }
    @Test fun `contradictory provider content is quarantined with no partial append`() = store().use { s ->
        val r = ingestor.ingest(s, listOf(frame(bar()), frame(bar(close = "3"), receipt(1, 120))), emptyList(), stamp(120))
        assertFalse(r.committed); assertTrue(r.candidates.isEmpty())
        assertEquals(DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION, r.quarantine.single().reason)
        assertNull(s.readReceipt(receipt().position))
    }
    @Test fun `storage receipts conflict remains typed and existing evidence remains unchanged`() = store().use { s ->
        val first = ingestor.ingest(s, listOf(frame(quote("1.0", "2"))), emptyList(), stamp(60))
        assertTrue(first.committed)
        val second = ingestor.ingest(s, listOf(frame(quote("1.00", "2"))), emptyList(), stamp(60))
        assertFalse(second.committed); assertEquals(MarketStorageError.RECEIPT_CONFLICT, second.storageError)
        assertEquals((first.parsed.single() as DatasetParseOutcome.Market).envelope, s.readReceipt(receipt().position))
        assertTrue(s.verifyIntegrity().valid)
    }
    @Test fun `independent source sessions preserve the same symbol and time without merging evidence`() = store().use { s ->
        val real = ingestor.ingest(s, listOf(frame(bar())), emptyList(), stamp(60))
        val synthetic = OfflineDatasetBatchIngestor(testConfig).ingest(s,
            listOf(frame(bar(), receipt(session = "TEST"))), emptyList(), stamp(60))
        assertTrue(real.committed); assertTrue(synthetic.committed)
        assertNotEquals(real.candidates.single().identity, synthetic.candidates.single().identity)
        assertEquals(IngestSequence(0), s.readHighWater(IngestSessionId("A")))
        assertEquals(IngestSequence(0), s.readHighWater(IngestSessionId("TEST")))
        assertTrue(s.verifyIntegrity().valid)
    }
    @Test fun `new older evidence cannot silently rewrite a committed canonical history`() = store().use { s ->
        val first = ingestor.ingest(s, listOf(frame(bar())), emptyList(), stamp(60))
        val earlier = ingestor.ingest(s, listOf(frame(bar(), receipt(0, 30, session = "OLDER"))), emptyList(), stamp(60))
        assertFalse(earlier.committed); assertEquals(MarketStorageError.REVISION_CONFLICT, earlier.storageError)
        assertNull(s.readReceipt(receipt(session = "OLDER").position))
        assertEquals(first.candidates.single(), s.readRevision(first.candidates.single().revisionIdentity))
        assertTrue(s.verifyIntegrity().valid)
    }
}
