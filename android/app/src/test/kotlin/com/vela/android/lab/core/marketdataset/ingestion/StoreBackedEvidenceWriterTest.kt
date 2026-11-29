package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Disposable file-backed JDBC databases only. V2 and V3 dispositions at the collector write boundary. */
class StoreBackedEvidenceWriterTest {
    @TempDir lateinit var temp: Path
    private lateinit var sql: JdbcMarketConnection
    private lateinit var store: MarketDatasetStore
    private lateinit var writer: StoreBackedEvidenceWriter
    private val next = mutableMapOf<String, Long>()

    @BeforeEach fun open() {
        sql = JdbcMarketConnection(temp.resolve("writer.db"))
        store = MarketDatasetStore.open(sql, DatasetId("3a5-writer-disposable"))
        writer = StoreBackedEvidenceWriter(store, iexConfig)
    }

    @AfterEach fun close() = store.close()

    private fun write(text: String, at: Long, session: String = "B", received: Long = at): EvidenceWriteResult {
        val sequence = next.getOrDefault(session, 0L)
        val result = writer.write(IngestSessionId(session), IngestSequence(sequence), 0, text, stamp(received), stamp(at))
        if (result is EvidenceWriteResult.Committed) next[session] = sequence + result.receipts.size
        return result
    }
    private fun committed(result: EvidenceWriteResult) = (result as EvidenceWriteResult.Committed).receipts
    private fun kinds(result: EvidenceWriteResult) = committed(result).map { it.kind }
    private fun dump() = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }
    private fun revisions() = sql.query("SELECT * FROM canonical_revisions ORDER BY logical_id,revision_number")

    private fun refused(rejection: EvidenceRejection, stored: Boolean = false, action: () -> EvidenceWriteResult) {
        val before = dump()
        assertEquals(EvidenceWriteResult.Rejected(rejection, stored), action())
        assertEquals(before, dump(), "a refused write must not change any table")
        assertTrue(store.verifyIntegrity().valid)
    }

    @Test fun `acknowledgement distinguishes new bar duplicate receipt correction and non bar`() {
        assertEquals(listOf(AcknowledgedKind.NON_BAR, AcknowledgedKind.NEW_BAR), kinds(write("[${quote()},${bar()}]", 60)))
        assertEquals(listOf(AcknowledgedKind.DUPLICATE_BAR), kinds(write(bar(close = "2.0"), 70)))
        assertEquals(listOf(AcknowledgedKind.BAR_CORRECTION), kinds(write(bar("u", "3"), 120)))
        assertEquals(listOf(AcknowledgedKind.DUPLICATE_BAR), kinds(write(bar("u", "3.0"), 130)))
        assertEquals(5L, sql.count("raw_receipts")); assertEquals(2L, sql.count("canonical_revisions"))
        assertEquals(IngestSequence(4), store.readHighWater(IngestSessionId("B")))
        assertTrue(store.verifyIntegrity().valid)
    }

    @Test fun `identical receipt retry is not a new acknowledgement and writes nothing`() {
        committed(write(bar(), 60))
        refused(EvidenceRejection.IDENTICAL_RECEIPT_RETRY) {
            writer.write(IngestSessionId("B"), IngestSequence(0), 0, bar(), stamp(60), stamp(60))
        }
        committed(write(bar("u", "3"), 120))
        // The retried original is already superseded: still reported as a retry, never as a redelivery or success.
        refused(EvidenceRejection.IDENTICAL_RECEIPT_RETRY) {
            writer.write(IngestSessionId("B"), IngestSequence(0), 0, bar(), stamp(60), stamp(60))
        }
        refused(EvidenceRejection.SESSION_SEQUENCE_CONFLICT) {
            writer.write(IngestSessionId("B"), IngestSequence(0), 0, bar(close = "2.5"), stamp(60), stamp(60))
        }
        // Same position and superseded content with another receipt clock is a conflict, not a redelivery.
        refused(EvidenceRejection.SESSION_SEQUENCE_CONFLICT) {
            writer.write(IngestSessionId("B"), IngestSequence(0), 0, bar(), stamp(70), stamp(70))
        }
        refused(EvidenceRejection.SESSION_SEQUENCE_CONFLICT) {
            writer.write(IngestSessionId("B"), IngestSequence(5), 0, quote(), stamp(130), stamp(130))
        }
    }

    /** 3.a.6 refuses earlier availability outright; the rewrite refusal is reached by an earlier receipt clock. */
    @Test fun `V2 late duplicate with earlier availability keeps the committed revision and is refused`() {
        committed(write(bar(), 60))
        val committedRevision = revisions()
        refused(EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION) { write(bar(), 30, session = "LATE") }
        refused(EvidenceRejection.LATE_EVIDENCE_WOULD_REWRITE_COMMITTED) { write(bar(), 60, session = "LATE", received = 30) }
        assertEquals(committedRevision, revisions())
        assertNull(store.readHighWater(IngestSessionId("LATE")))
    }

    @Test fun `V2 tied duplicate from an earlier sorting session is ambiguous while a later sorting one is stored`() {
        committed(write(bar(), 60))
        val committedRevision = revisions()
        refused(EvidenceRejection.AMBIGUOUS_CROSS_SESSION_ORDER) { write(bar(), 60, session = "A") }
        assertEquals(listOf(AcknowledgedKind.DUPLICATE_BAR), kinds(write(bar(), 60, session = "C")))
        assertEquals(committedRevision, revisions())
        assertEquals(2L, sql.count("raw_receipts"))
    }

    @Test fun `V2 late correction behind a committed head is refused without rewriting it`() {
        committed(write(bar(), 60)); committed(write(bar("u", "3"), 120))
        val committedRevisions = revisions()
        refused(EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION) { write(bar("u", "2.5"), 90, session = "LATE") }
        refused(EvidenceRejection.LATE_EVIDENCE_WOULD_REWRITE_COMMITTED) {
            write(bar("u", "3"), 120, session = "LATE", received = 90)
        }
        assertEquals(committedRevisions, revisions())
    }

    @Test fun `V3 redelivered original cannot replace the correction`() {
        committed(write(bar(), 60)); committed(write(bar("u", "3"), 120))
        val head = revisions()
        refused(EvidenceRejection.ORIGINAL_REDELIVERED_AFTER_CORRECTION, stored = true) { write(bar(), 180) }
        // Same values with another spelling are not the stored content, but are the same original redelivered.
        refused(EvidenceRejection.ORIGINAL_REDELIVERED_AFTER_CORRECTION) { write(bar(close = "2.0"), 180) }
        assertEquals(head, revisions())
        assertEquals(listOf(AcknowledgedKind.DUPLICATE_BAR), kinds(write(bar("u", "3"), 200)))
    }

    @Test fun `V3 exact redelivery of a superseded update fails closed`() {
        committed(write(bar(), 60)); committed(write(bar("u", "3"), 120)); committed(write(bar("u", "2.5"), 180))
        val head = revisions()
        refused(EvidenceRejection.SUPERSEDED_UPDATE_REDELIVERED, stored = true) { write(bar("u", "3"), 240) }
        assertEquals(head, revisions())
        // A provider update that returns to older values with different content remains a correction.
        assertEquals(listOf(AcknowledgedKind.BAR_CORRECTION), kinds(write(bar("u", "3.00"), 300)))
    }

    @Test fun `V3 repeated updates are stored as duplicates without new revisions`() {
        committed(write(bar(), 60)); committed(write(bar("u", "3"), 120))
        repeat(3) { assertEquals(listOf(AcknowledgedKind.DUPLICATE_BAR), kinds(write(bar("u", "3"), 130L + it))) }
        assertEquals(2L, sql.count("canonical_revisions")); assertEquals(5L, sql.count("raw_receipts"))
    }

    @Test fun `V3 update before its original is unresolved and the original is accepted afterwards`() {
        refused(EvidenceRejection.UNRESOLVED_PARENT) { write(bar("u", "3"), 60) }
        assertEquals(listOf(AcknowledgedKind.NEW_BAR), kinds(write(bar(), 90)))
        assertEquals(IngestSequence(0), store.readHighWater(IngestSessionId("B")))
    }

    @Test fun `V3 clock regressed update ordered before its original is reported as such`() {
        committed(write(bar(), 60))
        refused(EvidenceRejection.UPDATE_ORDERED_BEFORE_ORIGINAL) { write(bar("u"), 60, received = 30) }
        refused(EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION) { write(bar("u", "3"), 30) }
    }

    @Test fun `V3 equal availability with different values is ambiguous in either order`() {
        refused(EvidenceRejection.AMBIGUOUS_REVISION_ORDER) { write("[${bar()},${bar("u", "3")}]", 60) }
        refused(EvidenceRejection.AMBIGUOUS_REVISION_ORDER) { write("[${bar("u", "3")},${bar()}]", 60) }
        committed(write(bar(), 90))
        refused(EvidenceRejection.AMBIGUOUS_REVISION_ORDER) { write(bar("u", "3"), 90) }
    }

    @Test fun `V3 equal availability with equal values follows receipt sequence and never invents provider order`() {
        refused(EvidenceRejection.UNRESOLVED_PARENT) { write("[${bar("u")},${bar()}]", 60) }
        assertEquals(listOf(AcknowledgedKind.NEW_BAR, AcknowledgedKind.DUPLICATE_BAR), kinds(write("[${bar()},${bar("u")}]", 60)))
    }

    @Test fun `V3 contradictory originals fail closed`() {
        committed(write(bar(), 60))
        refused(EvidenceRejection.CONTRADICTORY_PROVIDER_CONTENT) { write(bar(close = "2.5"), 120) }
    }

    @Test fun `provider native identity conflict is typed and rolled back`() {
        fun trade(price: String) = """{"T":"t","S":"SPY","p":$price,"s":1,"i":7,"t":"1970-01-01T00:00:00Z"}"""
        refused(EvidenceRejection.PROVIDER_ID_CONFLICT) { write("[${trade("1.00")},${trade("2.00")}]", 60) }
        committed(write(trade("1.00"), 60))
        refused(EvidenceRejection.PROVIDER_ID_CONFLICT) { write(trade("2.00"), 70) }
    }

    @Test fun `misaligned bar timestamp is an invalid timestamp`() {
        refused(EvidenceRejection.INVALID_TIMESTAMP) { write(bar(time = "1970-01-01T00:00:30Z"), 120) }
    }

    @Test fun `writer never defers evidence so nothing is stored without canonical validation`() {
        committed(write(bar(), 120))
        // A receipt ordered before the remembered one still replays against all remembered evidence.
        refused(EvidenceRejection.UPDATE_ORDERED_BEFORE_ORIGINAL) { write(bar("u"), 120, received = 60) }
        refused(EvidenceRejection.CONTRADICTORY_PROVIDER_CONTENT) { write(bar(close = "3"), 600) }
        // An update behind a later duplicate could leave evidence that no longer replays; since 3.a.6 its earlier
        // availability is refused before it reaches the ingestor.
        committed(write(bar(), 600))
        refused(EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION) { write(bar("u", "3"), 300) }
    }

    @Test fun `M1 the availability clock may repeat but never go back for any new evidence or session`() {
        committed(write(quote(), 120))
        refused(EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION) { write(quote(), 119) }
        refused(EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION) { write(bar(time = "1970-01-01T00:01:00Z"), 119) }
        refused(EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION) { write(bar(), 119, session = "OTHER") }
        // Equality is allowed, and an older event time is ordinary out of order data.
        committed(write(bar(time = "1970-01-01T00:01:00Z"), 120))
        committed(write(bar(), 120, session = "OTHER"))
        assertEquals(3L, sql.count("raw_receipts"))
    }

    @Test fun `M1 the writer guarantee is in memory and does not cover another writer`() {
        committed(write(bar(), 600))
        writer = StoreBackedEvidenceWriter(store, iexConfig)
        // A new writer accepts an earlier availability for another minute: cross writer order stays unproven.
        committed(write(bar(time = "1970-01-01T00:01:00Z"), 120, session = "NEW"))
    }

    @Test fun `L3 a retry that materializes a missing revision is a state change not an unchanged retry`() {
        val late = event(bar(), receipt(0, 120, session = "B"))
        legacyDeferredWrite(store, emptyList(), listOf(late), stamp(60))
        assertEquals(1L, sql.count("raw_receipts")); assertEquals(0L, sql.count("canonical_revisions"))
        fun retry() = writer.write(IngestSessionId("B"), IngestSequence(0), 0, bar(), stamp(120), stamp(120))
        assertEquals(EvidenceWriteResult.StateChanged(0, 1), retry())
        assertEquals(1L, sql.count("canonical_revisions")); assertTrue(store.verifyIntegrity().valid)
        // A state change blocks this writer. Another instance still classifies the unchanged retry as one.
        refused(EvidenceRejection.RECONCILIATION_PENDING) { retry() }
        writer = StoreBackedEvidenceWriter(store, iexConfig)
        refused(EvidenceRejection.IDENTICAL_RECEIPT_RETRY) { retry() }
    }

    @Test fun `L3 a partly new batch is reported as the change it committed`() {
        committed(write(quote(), 60))
        val other = StoreBackedEvidenceWriter(store, iexConfig)
        val result = other.write(IngestSessionId("B"), IngestSequence(0), 0, "[${quote()},${quote("0.2", "0.3")}]",
            stamp(60), stamp(60))
        assertEquals(EvidenceWriteResult.StateChanged(1, 0), result)
        assertEquals(2L, sql.count("raw_receipts")); assertEquals(IngestSequence(1), store.readHighWater(IngestSessionId("B")))
    }

    @Test fun `ingestion refuses evidence later than its cutoff so nothing unvalidated is stored`() {
        // Entry finding E1, corrected at the ingestion boundary by 3.a.5-R1.
        val ingestor = OfflineDatasetBatchIngestor(iexConfig)
        val early = ingestor.ingest(store, listOf(frame(bar("u", "3"), receipt(0, 120))), emptyList(), stamp(60))
        assertFalse(early.committed); assertEquals(DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF, early.quarantine.single().reason)
        assertEquals(0L, sql.count("raw_receipts")); assertNull(store.readHighWater(IngestSessionId("A")))
        assertTrue(ingestor.ingest(store, listOf(frame(bar())), emptyList(), stamp(60)).committed)
    }

    @Test fun `history capacity is explicit counts only bar receipts and never evicts silently`() {
        writer = StoreBackedEvidenceWriter(store, iexConfig, barHistoryCapacity = 2)
        committed(write(bar(), 60)); committed(write(bar(time = "1970-01-01T00:01:00Z"), 120))
        refused(EvidenceRejection.BAR_HISTORY_CAPACITY) { write(bar(time = "1970-01-01T00:02:00Z"), 180) }
        refused(EvidenceRejection.BAR_HISTORY_CAPACITY) { write(bar("u", "3"), 200) }
        assertEquals(listOf(AcknowledgedKind.NON_BAR), kinds(write(quote(), 200)))
        assertThrows(IllegalArgumentException::class.java) { StoreBackedEvidenceWriter(store, iexConfig, MAX_WRITER_BAR_HISTORY + 1) }
        assertThrows(IllegalArgumentException::class.java) { StoreBackedEvidenceWriter(store, iexConfig, 0) }
    }

    @Test fun `one minute reaching the published history bound is refused and the bound is not raised`() {
        // 512 combined prior and new items is the published limit; the 513th receipt of one minute cannot be proven.
        // 64 bars per frame stays inside the published 1024-node frame bound.
        repeat(8) { batch -> committed(write(List(64) { bar() }.joinToString(",", "[", "]"), 60L + batch)) }
        assertEquals(MAX_CANONICAL_EVIDENCE.toLong(), sql.count("raw_receipts"))
        refused(EvidenceRejection.BAR_HISTORY_CAPACITY) { write(bar(), 100) }
        committed(write(bar(time = "1970-01-01T00:01:00Z"), 120))
    }

    @Test fun `capability cannot forge a revision from rejected control or malformed text`() {
        refused(EvidenceRejection.UNRESOLVED_PARENT) { write(bar("u", "99").replace("\"h\":3", "\"h\":99"), 60) }
        refused(EvidenceRejection.INVALID_INPUT) { write("""{"T":"success","msg":"connected"}""", 60) }
        refused(EvidenceRejection.INVALID_INPUT) { write("[${bar()},{\"T\":\"x\"}]", 60) }
        refused(EvidenceRejection.INVALID_INPUT) { write("{", 60) }
        refused(EvidenceRejection.INVALID_INPUT) { write("[]", 60) }
        refused(EvidenceRejection.INVALID_INPUT) {
            writer.write(IngestSessionId("B"), IngestSequence(Long.MAX_VALUE), 0, bar(), stamp(60), stamp(60))
        }
        assertNull(store.readHighWater(IngestSessionId("B")))
    }

    @Test fun `inspection classifies every element and writes nothing`() {
        val before = dump()
        val mixed = writer.inspect("""[${bar()},{"T":"subscription"},{"T":"b"}]""", stamp(60), stamp(60))
        assertNull(mixed.unreadable)
        assertEquals(InspectedElement.Market("SPY", RawMarketEventType.BAR, stamp(0)), mixed.elements[0])
        assertEquals(InspectedElement.Control(DatasetControlKind.SUBSCRIPTION), mixed.elements[1])
        assertTrue(mixed.elements[2] is InspectedElement.Invalid)
        assertEquals(DatasetIngestionReason.MALFORMED_JSON, writer.inspect("{", stamp(60), stamp(60)).unreadable)
        assertEquals(DatasetIngestionReason.CONTEXT_COUNT, writer.inspect("[]", stamp(60), stamp(60)).unreadable)
        assertEquals(DatasetIngestionReason.LIMIT_EXCEEDED,
            writer.inspect(List(129) { "1" }.joinToString(",", "[", "]"), stamp(60), stamp(60)).unreadable)
        assertEquals(before, dump())
    }

    @Test fun `session availability reflects durable receipts and a closed store is unavailable`() {
        assertEquals(SessionAvailability.UNUSED, writer.sessionAvailability(IngestSessionId("B")))
        committed(write(quote(), 60))
        assertEquals(SessionAvailability.ALREADY_PERSISTED, writer.sessionAvailability(IngestSessionId("B")))
        store.close()
        assertEquals(SessionAvailability.UNAVAILABLE, writer.sessionAvailability(IngestSessionId("B")))
    }

    @Test fun `storage failure is confirmed unchanged while an unreadable outcome stays unconfirmed`() {
        sql.failAfterSql = "INSERT INTO bar_lineage"
        refused(EvidenceRejection.STORAGE_FAILURE) { write(bar(), 60) }
        sql.failAfterSql = null
        store.close()
        assertEquals(EvidenceWriteResult.Unconfirmed, write(bar(), 60))
        assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.RECONCILIATION_PENDING), write(bar(), 60))
    }
}
