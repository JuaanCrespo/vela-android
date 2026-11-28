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
 * 3.a.5-R1: validated writes never store evidence their evaluation did not cover. Disposable file-backed
 * JDBC databases only.
 */
class FutureCutoffEvidenceTest {
    @TempDir lateinit var temp: Path
    private val dataset = DatasetId("3a5-r1-disposable")
    private val ingest = OfflineDatasetBatchIngestor(iexConfig)
    private lateinit var sql: JdbcMarketConnection
    private lateinit var store: MarketDatasetStore

    @BeforeEach fun open() {
        sql = JdbcMarketConnection(temp.resolve("cutoff.db"))
        store = MarketDatasetStore.open(sql, dataset)
    }

    @AfterEach fun close() = store.close()

    private fun dump() = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }
    private fun DatasetBatchResult.raw() = parsed.filterIsInstance<DatasetParseOutcome.Market>().map { it.envelope }
    private fun position(session: String, sequence: Long) = IngestPosition(IngestSessionId(session), IngestSequence(sequence))

    private fun accepted(frames: List<DatasetInputFrame>, history: List<RawMarketEventEnvelope>, cutoff: Long): DatasetBatchResult =
        ingest.ingest(store, frames, history, stamp(cutoff)).also { result ->
            assertTrue(result.committed, "${result.storageError} ${result.quarantine.map { it.reason }}")
        }

    /** Refused by the ingestion boundary itself, before storage: one diagnostic per later receipt, nothing written. */
    private fun refusedAsLater(frames: List<DatasetInputFrame>, history: List<RawMarketEventEnvelope>, cutoff: MarketTimestamp,
        vararg later: IngestPosition) {
        val before = dump()
        val result = ingest.ingest(store, frames, history, cutoff)
        assertFalse(result.committed); assertNull(result.appendResult); assertNull(result.storageError)
        assertTrue(result.candidates.isEmpty())
        assertEquals(later.toList(), result.quarantine.map { it.receipt })
        assertTrue(result.quarantine.all { it.reason == DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF })
        assertEquals(before, dump())
    }

    /** Refused inside the storage transaction: new evidence would sit behind something already stored. */
    private fun refusedAsStale(frames: List<DatasetInputFrame>, history: List<RawMarketEventEnvelope>, cutoff: Long) {
        val before = dump()
        val result = ingest.ingest(store, frames, history, stamp(cutoff))
        assertFalse(result.committed); assertNull(result.appendResult)
        assertEquals(MarketStorageError.HISTORY_INCOMPLETE, result.storageError)
        assertEquals(DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE, result.quarantine.single().reason)
        assertEquals(before, dump())
    }

    private fun refusedByReplay(frames: List<DatasetInputFrame>, history: List<RawMarketEventEnvelope>, cutoff: Long,
        reason: DatasetIngestionReason) {
        val before = dump()
        val result = ingest.ingest(store, frames, history, stamp(cutoff))
        assertFalse(result.committed); assertEquals(reason, result.quarantine.single().reason)
        assertEquals(before, dump())
    }

    /** All stored bar evidence of each minute still replays to exactly the stored revisions. */
    private fun assertStoredHistoryReplays() {
        val evidence = sql.query("SELECT session_id,sequence FROM raw_receipts WHERE event_type IN ('BAR','BAR_UPDATE')")
            .map { store.readReceipt(position(it.getValue("session_id")!!, it.getValue("sequence")!!.toLong()))!! }
        val replay = MinuteBarCanonicalizer(iexConfig).canonicalize(evidence, evidence.maxOf { it.availableAt })
        assertTrue(replay.quarantine.isEmpty(), replay.quarantine.map { it.reason }.toString())
        val stored = sql.query("SELECT revision_id FROM canonical_revisions ORDER BY start_sec,revision_number")
            .map { store.readRevision(MarketFingerprint(it.getValue("revision_id")!!))!! }
        assertEquals(replay.bars.sortedWith(compareBy({ it.identity.startTime }, { it.revision.number })), stored)
        assertTrue(store.verifyIntegrity().valid)
    }

    @Test fun `future update without an original is refused before any write`() {
        refusedAsLater(listOf(frame(bar("u", "3"), receipt(0, 120))), emptyList(), stamp(60), position("A", 0))
        assertEquals(0L, sql.count("ingest_sessions")); assertNull(store.readHighWater(IngestSessionId("A")))
        val original = accepted(listOf(frame(bar())), emptyList(), 60)
        val update = accepted(listOf(frame(bar("u", "3"), receipt(1, 120))), original.raw(), 120)
        assertEquals(MarketAppendResult(1, 0, 1, 1), update.appendResult)
        assertStoredHistoryReplays()
    }

    @Test fun `future contradictory bar is refused with its batch and cannot poison the minute`() {
        refusedAsLater(listOf(frame(bar()), frame(bar(close = "3"), receipt(1, 120))), emptyList(), stamp(60), position("A", 1))
        assertEquals(0L, sql.count("raw_receipts"))
        val first = accepted(listOf(frame(bar())), emptyList(), 60)
        // Evaluated at its own availability the contradiction is judged, refused and therefore never stored.
        refusedByReplay(listOf(frame(bar(close = "3"), receipt(1, 120))), first.raw(), 120,
            DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION)
        accepted(listOf(frame(bar("u", "2.5"), receipt(1, 180))), first.raw(), 180)
        assertStoredHistoryReplays()
    }

    @Test fun `valid and later evidence in one batch writes none of it until resubmitted explicitly`() {
        val quoteFrame = frame(quote()); val original = frame(bar(), receipt(1))
        refusedAsLater(listOf(quoteFrame, original, frame(bar(close = "3"), receipt(2, 120))), emptyList(), stamp(60), position("A", 2))
        assertEquals(0L, sql.count("ingest_sessions"))
        assertEquals(MarketAppendResult(2, 0, 1, 0), accepted(listOf(quoteFrame, original), emptyList(), 60).appendResult)
        assertEquals(IngestSequence(1), store.readHighWater(IngestSessionId("A")))
        assertStoredHistoryReplays()
    }

    @Test fun `every later receipt gets its own diagnostic`() {
        refusedAsLater(listOf(frame(bar()), frame(bar("u", "3"), receipt(1, 120)), frame(quote(), receipt(2, 180))),
            emptyList(), stamp(60), position("A", 1), position("A", 2))
    }

    @ParameterizedTest @ValueSource(strings = ["q", "t"])
    fun `later quotes and trades are refused like bars`(type: String) {
        val text = if (type == "q") quote() else """{"T":"t","S":"SPY","p":1.00,"s":1,"t":"1970-01-01T00:00:00Z"}"""
        refusedAsLater(listOf(frame(text, receipt(0, 120))), emptyList(), stamp(60), position("A", 0))
        assertEquals(MarketAppendResult(1, 0, 0, 0), accepted(listOf(frame(text, receipt(0, 120))), emptyList(), 120).appendResult)
    }

    @Test fun `availability equal to the cutoff is accepted and one nanosecond later is refused`() {
        fun at(sequence: Long, nanos: Int) = receipt(sequence, 120).copy(receivedAt = stamp(120, nanos), availableAt = stamp(120, nanos))
        val first = ingest.ingest(store, listOf(frame(bar(), at(0, 5))), emptyList(), stamp(120, 5))
        assertTrue(first.committed)
        val update = listOf(frame(bar("u", "3"), at(1, 6)))
        refusedAsLater(update, first.raw(), stamp(120, 5), position("A", 1))
        assertTrue(ingest.ingest(store, update, first.raw(), stamp(120, 6)).committed)
        assertStoredHistoryReplays()
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `same and cross session later evidence is refused without registering anything`(crossSession: Boolean) {
        val first = accepted(listOf(frame(bar())), emptyList(), 60)
        val context = receipt(if (crossSession) 0 else 1, 120, session = if (crossSession) "B" else "A")
        val update = listOf(frame(bar("u", "3"), context))
        refusedAsLater(update, first.raw(), stamp(60), context.position)
        assertEquals(1L, sql.count("ingest_sessions")); assertEquals(IngestSequence(0), store.readHighWater(IngestSessionId("A")))
        if (crossSession) assertNull(store.readHighWater(IngestSessionId("B")))
        accepted(update, first.raw(), 120)
        assertStoredHistoryReplays()
    }

    @Test fun `historical evaluation excludes later stored evidence and unchanged retries stay idempotent`() {
        val first = accepted(listOf(frame(bar())), emptyList(), 60)
        val update = frame(bar("u", "3"), receipt(1, 120))
        val second = accepted(listOf(update), first.raw(), 120)
        val before = dump()
        val historical = accepted(listOf(frame(bar())), second.raw(), 60)
        assertEquals(1, historical.deferred); assertEquals(first.candidates, historical.candidates)
        assertEquals(MarketAppendResult(0, 1, 0, 1), historical.appendResult)
        assertEquals(MarketAppendResult(0, 1, 0, 2), accepted(listOf(update), first.raw(), 120).appendResult)
        assertEquals(before, dump())
    }

    @Test fun `retry containing a stored later receipt needs a covering cutoff`() {
        val frames = listOf(frame(bar()), frame(bar("u", "3"), receipt(1, 120)))
        accepted(frames, emptyList(), 120)
        refusedAsLater(frames, emptyList(), stamp(60), position("A", 1))
        assertEquals(MarketAppendResult(0, 2, 0, 2), accepted(frames, emptyList(), 120).appendResult)
    }

    @Test fun `new evidence behind a committed correction is still refused as stale`() {
        val committed = accepted(listOf(frame(bar()), frame(bar("u", "3"), receipt(1, 120))), emptyList(), 120)
        refusedAsStale(listOf(frame(bar(), receipt(session = "NEW"))), committed.raw().take(1), 60)
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `new evidence cannot be placed behind a later stored duplicate that has no revision`(crossSession: Boolean) {
        // No receipt exceeds its cutoff here: the later duplicate was accepted properly and produced no revision.
        val original = accepted(listOf(frame(bar())), emptyList(), 60)
        val duplicate = accepted(listOf(frame(bar(), receipt(1, 200))), original.raw(), 200)
        assertEquals(MarketAppendResult(1, 0, 0, 1), duplicate.appendResult)
        val session = if (crossSession) "B" else "A"
        val sequence = if (crossSession) 0L else 2L
        val early = listOf(frame(bar("u", "3"), receipt(sequence, 100, session = session)))
        refusedAsStale(early, original.raw(), 100)
        // Judged against all stored evidence it contradicts the later original, so it is never stored.
        refusedByReplay(early, original.raw() + duplicate.raw(), 200, DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION)
        accepted(listOf(frame(bar("u", "2.5"), receipt(sequence, 300, session = session))), original.raw() + duplicate.raw(), 300)
        assertStoredHistoryReplays()
    }

    @Test fun `consistent evidence behind a later duplicate is accepted at a covering cutoff`() {
        val original = accepted(listOf(frame(bar())), emptyList(), 60)
        val duplicate = accepted(listOf(frame(bar(), receipt(1, 200))), original.raw(), 200)
        val between = accepted(listOf(frame(bar(), receipt(2, 100))), original.raw() + duplicate.raw(), 200)
        assertEquals(MarketAppendResult(1, 0, 0, 1), between.appendResult)
        assertEquals(original.candidates, between.candidates)
        assertStoredHistoryReplays()
    }

    @Test fun `replay append enforces the cutoff inside the storage transaction`() {
        val a = event(); val laterQuote = event(quote(), receipt(1, 120))
        val registration = listOf(IngestSessionRegistration(a.ingestPosition.session, a.source))
        fun context(cutoff: Long, history: List<RawMarketEventEnvelope> = emptyList()) =
            MarketReplayContext(history, stamp(cutoff), DatasetSchemaVersion(1), CanonicalizationVersion(1))
        fun refused(batch: MarketAppendBatch, replay: MarketReplayContext) {
            val before = dump()
            val failure = assertThrows(MarketStorageException::class.java) { store.append(batch, replay) }
            assertEquals(MarketStorageError.EVIDENCE_AFTER_CUTOFF, failure.code)
            assertEquals(before, dump())
        }
        refused(MarketAppendBatch(registration, listOf(a)), context(59))
        refused(MarketAppendBatch(registration, listOf(a, laterQuote)), context(60))
        assertEquals(0L, sql.count("ingest_sessions"))
        val bars = MinuteBarCanonicalizer(iexConfig).canonicalize(listOf(a), stamp(60)).bars
        store.append(MarketAppendBatch(registration, listOf(a), bars), context(60))
        val laterRevision = bars.single().copy(receivedAt = stamp(120), availableAt = stamp(120),
            revision = BarRevision(1, bars.single().contentFingerprint))
        refused(MarketAppendBatch(revisions = listOf(laterRevision)), context(60, listOf(a)))
        assertEquals(1, store.append(MarketAppendBatch(registration, listOf(laterQuote)), context(120)).insertedReceipts)
        assertStoredHistoryReplays()
    }

    @Test fun `refusal leaves identical rows across close and reopen`() {
        val first = accepted(listOf(frame(bar())), emptyList(), 60)
        val update = listOf(frame(bar("u", "3"), receipt(1, 120)))
        refusedAsLater(update, first.raw(), stamp(60), position("A", 1))
        val before = dump()
        store.close()
        open()
        assertEquals(before, dump()); assertEquals(IngestSequence(0), store.readHighWater(IngestSessionId("A")))
        accepted(update, first.raw(), 120)
        assertStoredHistoryReplays()
    }
}
