package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class DatasetIngestionRemediationTest {
    @TempDir lateinit var temp: Path
    private val dataset = DatasetId("3a4-r1-disposable")
    private val ingest = OfflineDatasetBatchIngestor(iexConfig)

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `omitted committed head cannot acknowledge a return to old content`(crossSession: Boolean) {
        val sql = JdbcMarketConnection(temp.resolve("history.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val first = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
            assertTrue(first.committed)
            val a = (first.parsed.single() as DatasetParseOutcome.Market).envelope
            val second = ingest.ingest(store, listOf(frame(bar("u", "3"),
                receipt(if (crossSession) 0 else 1, 120, session = if (crossSession) "B" else "A"))), listOf(a), stamp(120))
            assertTrue(second.committed)
            val context = receipt(if (crossSession) 0 else 2, 180, session = if (crossSession) "C" else "A")
            val stale = ingest.ingest(store, listOf(frame(bar("u", "2"), context)), listOf(a), stamp(180))
            assertFalse(stale.committed)
            assertNull(stale.appendResult)
            assertEquals(DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE, stale.quarantine.single().reason)
            assertEquals(MarketStorageError.HISTORY_INCOMPLETE, stale.storageError)
            assertEquals(2L, sql.count("raw_receipts")); assertEquals(2L, sql.count("canonical_revisions"))
            assertNull(store.readReceipt(context.position))
            assertEquals(if (crossSession) null else IngestSequence(1), store.readHighWater(context.position.session))
            assertEquals(second.candidates.last(), store.readRevision(second.candidates.last().revisionIdentity))
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `oversized lazy contexts are rejected without traversal or retention`() {
        var reads = 0
        val lazy = object : AbstractList<DatasetReceiptContext>() {
            override val size = 10_000
            override fun get(index: Int): DatasetReceiptContext { reads++; return receipt() }
        }
        val input = DatasetInputFrame("{}", lazy)
        assertEquals(0, reads)
        assertTrue(input.contexts.isEmpty())
        val result = AlpacaDatasetParser(iexConfig).parse(input).single() as DatasetParseOutcome.Quarantined
        assertEquals(DatasetIngestionReason.LIMIT_EXCEEDED, result.diagnostic.reason)
        assertEquals(0, reads)
        assertEquals(10_000, input.contextCount)
        assertTrue(input.contextLimitExceeded)
    }

    @Test fun `different overflow batches have distinct safe diagnostic correlation`() {
        val sql = JdbcMarketConnection(temp.resolve("overflow.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val first = ingest.ingest(store, List(129) { frame("DO_NOT_ECHO_SECRET") }, emptyList(), stamp(60))
            val second = ingest.ingest(store, List(130) { frame("DIFFERENT_SECRET") }, emptyList(), stamp(60))
            assertFalse(first.committed); assertFalse(second.committed)
            assertNotEquals(first.quarantine.single().frameFingerprint, second.quarantine.single().frameFingerprint)
            assertEquals(129, first.quarantine.single().batch!!.rejectedFrames)
            assertEquals(130, second.quarantine.single().batch!!.rejectedFrames)
            assertFalse(first.quarantine.toString().contains("DO_NOT_ECHO_SECRET"))
            assertEquals(0L, sql.count("raw_receipts")); assertNull(store.readHighWater(IngestSessionId("A")))
        }
    }

    private fun DatasetBatchResult.raw() = parsed.filterIsInstance<DatasetParseOutcome.Market>().map { it.envelope }
    private fun twoRevisions(store: MarketDatasetStore): DatasetBatchResult =
        ingest.ingest(store, listOf(frame(bar()), frame(bar("u", "3"), receipt(1, 120))), emptyList(), stamp(120))
            .also { assertTrue(it.committed); assertEquals(2, it.candidates.size) }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `complete cross batch history appends the reversal with contiguous content parent`(crossSession: Boolean) {
        val sql = JdbcMarketConnection(temp.resolve("complete.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val first = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
            val second = ingest.ingest(store, listOf(frame(bar("u", "3"),
                receipt(if (crossSession) 0 else 1, 120, session = if (crossSession) "B" else "A"))), first.raw(), stamp(120))
            assertTrue(second.committed)
            val final = ingest.ingest(store, listOf(frame(bar("u", "2"),
                receipt(if (crossSession) 0 else 2, 180, session = if (crossSession) "C" else "A"))),
                (first.raw() + second.raw()).reversed(), stamp(180))
            assertTrue(final.committed); assertTrue(final.quarantine.isEmpty())
            assertEquals(listOf(0L, 1L, 2L), final.candidates.map { it.revision.number })
            assertEquals(second.candidates.last().contentFingerprint, final.candidates.last().revision.previousRevisionFingerprint)
            assertEquals("2", final.candidates.last().close.toString())
            assertEquals(first.candidates.single(), final.candidates.first())
            assertEquals(3L, sql.count("raw_receipts")); assertEquals(3L, sql.count("canonical_revisions"))
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `identical historical operation retry remains idempotent after a later committed head`() {
        val sql = JdbcMarketConnection(temp.resolve("retry.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val initial = twoRevisions(store)
            val retry = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
            assertTrue(retry.committed); assertEquals(MarketAppendResult(0, 1, 0, 1), retry.appendResult)
            assertEquals(listOf(initial.candidates.first()), retry.candidates)
            assertEquals(IngestSequence(1), store.readHighWater(IngestSessionId("A")))
            assertEquals(2L, sql.count("raw_receipts")); assertEquals(2L, sql.count("canonical_revisions"))
            assertEquals(initial.candidates.last(), store.readRevision(initial.candidates.last().revisionIdentity))
        }
    }

    /** Same receipts as an idempotent retry; only the claimed cutoff differs. No new receipt is involved. */
    @ParameterizedTest @ValueSource(longs = [120, 600])
    fun `superseded content cannot be retried as current state`(cutoffSecond: Long) {
        val sql = JdbcMarketConnection(temp.resolve("current-retry.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            twoRevisions(store)
            val tables = MarketDatasetSchema.tables.keys
            val before = tables.associateWith { sql.query("SELECT * FROM $it") }
            val stale = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(cutoffSecond))
            assertFalse(stale.committed); assertNull(stale.appendResult)
            assertEquals(DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE, stale.quarantine.single().reason)
            assertEquals(MarketStorageError.HISTORY_INCOMPLETE, stale.storageError)
            assertEquals(before, tables.associateWith { sql.query("SELECT * FROM $it") })
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `identical later operation retry with its history remains idempotent after a newer head`() {
        val sql = JdbcMarketConnection(temp.resolve("later-retry.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val first = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
            val update = frame(bar("u", "3"), receipt(1, 120))
            val second = ingest.ingest(store, listOf(update), first.raw(), stamp(120))
            assertTrue(ingest.ingest(store, listOf(frame(bar("u", "2"), receipt(2, 180))),
                first.raw() + second.raw(), stamp(180)).committed)
            val tables = MarketDatasetSchema.tables.keys
            val before = tables.associateWith { sql.query("SELECT * FROM $it") }
            val retry = ingest.ingest(store, listOf(update), first.raw(), stamp(120))
            assertTrue(retry.committed); assertEquals(MarketAppendResult(0, 1, 0, 2), retry.appendResult)
            assertEquals(second.candidates, retry.candidates)
            assertEquals(before, tables.associateWith { sql.query("SELECT * FROM $it") })
        }
    }

    /** Known fail-closed limit: V1 keeps no operation ledger, so later evidence inside an old cutoff must be supplied. */
    @Test fun `verbatim retry needs evidence later committed inside its cutoff`() {
        val sql = JdbcMarketConnection(temp.resolve("late-visible.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val first = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(120))
            val duplicate = ingest.ingest(store, listOf(frame(bar(), receipt(0, 100, session = "B"))), first.raw(), stamp(120))
            assertTrue(duplicate.committed)
            val tables = MarketDatasetSchema.tables.keys
            val before = tables.associateWith { sql.query("SELECT * FROM $it") }
            val verbatim = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(120))
            assertFalse(verbatim.committed); assertEquals(MarketStorageError.HISTORY_INCOMPLETE, verbatim.storageError)
            val complete = ingest.ingest(store, listOf(frame(bar())), duplicate.raw(), stamp(120))
            assertEquals(MarketAppendResult(0, 1, 0, 1), complete.appendResult)
            assertEquals(first.candidates, complete.candidates)
            assertEquals(before, tables.associateWith { sql.query("SELECT * FROM $it") })
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `reordered identical complete operation retries all receipts and revisions`() {
        val sql = JdbcMarketConnection(temp.resolve("reorder.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val initial = twoRevisions(store)
            val retry = ingest.ingest(store, listOf(frame(bar("u", "3"), receipt(1, 120)), frame(bar())), emptyList(), stamp(120))
            assertEquals(MarketAppendResult(0, 2, 0, 2), retry.appendResult)
            assertEquals(initial.candidates, retry.candidates); assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `same content repeated provider original retains both receipts without volume inflation`() {
        val sql = JdbcMarketConnection(temp.resolve("repeat.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val first = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
            val repeat = ingest.ingest(store, listOf(frame(bar(close = "2.0"), receipt(1, 120))), first.raw(), stamp(120))
            assertEquals(MarketAppendResult(1, 0, 0, 1), repeat.appendResult)
            assertEquals(first.candidates, repeat.candidates)
            assertEquals("10", repeat.candidates.single().volume.toString())
            assertEquals(2L, sql.count("raw_receipts")); assertEquals(1L, sql.count("canonical_revisions"))
        }
    }

    @Test fun `repeated latest update with complete history is not a stale reversal`() {
        val sql = JdbcMarketConnection(temp.resolve("repeat-update.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val initial = twoRevisions(store)
            val repeat = ingest.ingest(store, listOf(frame(bar("u", "3.0"), receipt(2, 180))), initial.raw(), stamp(180))
            assertEquals(MarketAppendResult(1, 0, 0, 2), repeat.appendResult)
            assertEquals(initial.candidates, repeat.candidates); assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `coverage includes duplicate raw receipts not only canonical lineage`() {
        val sql = JdbcMarketConnection(temp.resolve("raw-coverage.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val first = ingest.ingest(store, listOf(frame(bar()), frame(bar(), receipt(1, 120))), emptyList(), stamp(120))
            assertTrue(first.committed); assertEquals(1, first.candidates.size)
            val stale = ingest.ingest(store, listOf(frame(bar("u", "3"), receipt(2, 180))), first.raw().take(1), stamp(180))
            assertFalse(stale.committed); assertEquals(MarketStorageError.HISTORY_INCOMPLETE, stale.storageError)
            assertEquals(2L, sql.count("raw_receipts")); assertEquals(1L, sql.count("canonical_revisions"))
            assertEquals(IngestSequence(1), store.readHighWater(IngestSessionId("A")))
        }
    }

    @Test fun `deferred persisted update cannot be omitted once its availability is visible`() {
        val sql = JdbcMarketConnection(temp.resolve("deferred.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            // State written before 3.a.5-R1: the correction is stored but no revision accounts for it yet.
            val initial = listOf(event(), event(bar("u", "3"), receipt(1, 120)))
            assertEquals(1, legacyDeferredWrite(store, emptyList(), initial, stamp(60)).size)
            val last = frame(bar("u", "2"), receipt(2, 180))
            val stale = ingest.ingest(store, listOf(last), initial.take(1), stamp(180))
            assertFalse(stale.committed); assertEquals(MarketStorageError.HISTORY_INCOMPLETE, stale.storageError)
            assertEquals(2L, sql.count("raw_receipts")); assertEquals(1L, sql.count("canonical_revisions"))
            val complete = ingest.ingest(store, listOf(last), initial, stamp(180))
            assertTrue(complete.committed); assertEquals(3, complete.candidates.size)
            assertEquals(listOf("2", "3", "2"), complete.candidates.map { it.close.toString() })
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `nanosecond historical cutoff retries do not expose the future committed correction`() {
        val sql = JdbcMarketConnection(temp.resolve("nanos.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val context = receipt(1, 120).copy(receivedAt = stamp(120, 999_999_999), availableAt = stamp(120, 999_999_999))
            val update = frame(bar("u", "3"), context)
            // One nanosecond before the correction is available it is refused, together with the rest of its batch.
            val early = ingest.ingest(store, listOf(frame(bar()), update), emptyList(), stamp(120, 999_999_998))
            assertFalse(early.committed); assertEquals(DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF, early.quarantine.single().reason)
            assertEquals(0L, sql.count("raw_receipts"))
            val initial = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(120, 999_999_998))
            assertTrue(initial.committed)
            val later = ingest.ingest(store, listOf(update), initial.raw(), stamp(120, 999_999_999))
            assertTrue(later.committed); assertEquals(2, later.candidates.size)
            val historical = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(120, 999_999_998))
            assertEquals(listOf(initial.candidates.single()), historical.candidates)
            assertEquals(MarketAppendResult(0, 1, 0, 1), historical.appendResult)
            assertEquals(stamp(60), store.readRevision(initial.candidates.single().revisionIdentity)!!.availableAt)
            assertEquals(stamp(120, 999_999_999), store.readRevision(later.candidates.last().revisionIdentity)!!.availableAt)
        }
    }

    @Test fun `new receipt cannot masquerade as historical retry behind committed future head`() {
        val sql = JdbcMarketConnection(temp.resolve("historical-write.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val initial = twoRevisions(store)
            val attempt = ingest.ingest(store, listOf(frame(bar(), receipt(session = "NEW"))), initial.raw().take(1), stamp(60))
            assertFalse(attempt.committed); assertEquals(MarketStorageError.HISTORY_INCOMPLETE, attempt.storageError)
            assertNull(store.readReceipt(receipt(session = "NEW").position))
            assertEquals(1L, sql.count("ingest_sessions")); assertEquals(2L, sql.count("raw_receipts"))
        }
    }

    @Test fun `close reopen retains persisted history authority over stale caller context`() {
        val file = temp.resolve("reopen.db")
        val initial = MarketDatasetStore.open(JdbcMarketConnection(file), dataset).use { twoRevisions(it) }
        val sql = JdbcMarketConnection(file)
        MarketDatasetStore.open(sql, dataset).use { store ->
            val result = ingest.ingest(store, listOf(frame(bar("u", "2"), receipt(2, 180))), initial.raw().take(1), stamp(180))
            assertFalse(result.committed); assertEquals(DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE, result.quarantine.single().reason)
            assertEquals(2L, sql.count("raw_receipts")); assertEquals(2L, sql.count("canonical_revisions"))
            assertEquals(IngestSequence(1), store.readHighWater(IngestSessionId("A")))
            initial.candidates.forEach { assertEquals(it, store.readRevision(it.revisionIdentity)) }
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @ParameterizedTest @ValueSource(strings = ["raw_receipts", "canonical_revisions", "bar_lineage", "bar_quality_flags"])
    fun `interrupted late correction rolls back every table and preserves original evidence`(failureTable: String) {
        val sql = JdbcMarketConnection(temp.resolve("interruption.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val initial = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
            val tables = MarketDatasetSchema.tables.keys
            val before = tables.associateWith { sql.query("SELECT * FROM $it") }
            sql.failAfterSql = "INSERT INTO $failureTable"
            val result = ingest.ingest(store, listOf(frame(bar("u", "3"), receipt(0, 120, session = "B"))), initial.raw(), stamp(120))
            sql.failAfterSql = null
            assertFalse(result.committed); assertNull(result.appendResult); assertEquals(MarketStorageError.SQL_FAILURE, result.storageError)
            assertEquals(before, tables.associateWith { sql.query("SELECT * FROM $it") })
            assertNull(store.readHighWater(IngestSessionId("B"))); assertTrue(store.verifyIntegrity().valid)
        }
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `parent fingerprint mismatch and missing predecessor fail without partial writes`(missing: Boolean) {
        val sql = JdbcMarketConnection(temp.resolve("parent.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val a = event(); val b = event(bar("u", "3"), receipt(1, 120))
            val canonical = MinuteBarCanonicalizer(iexConfig).canonicalize(listOf(a, b), stamp(120)).bars
            if (!missing) assertTrue(ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60)).committed)
            val revisions = listOf(if (missing) canonical.last() else canonical.last().copy(revision = BarRevision(1, MarketFingerprint("f".repeat(64)))))
            val before = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }
            val exception = assertThrows(MarketStorageException::class.java) {
                store.append(MarketAppendBatch(listOf(IngestSessionRegistration(a.ingestPosition.session, a.source)),
                    if (missing) listOf(a, b) else listOf(b), revisions), MarketReplayContext(emptyList(), stamp(120), DatasetSchemaVersion(1), CanonicalizationVersion(1)))
            }
            assertEquals(MarketStorageError.REVISION_PARENT, exception.code)
            assertEquals(before, MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") })
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `intervening writer after pure canonicalization is observed inside append transaction`() {
        val file = temp.resolve("interleaving.db")
        val sql = JdbcMarketConnection(file)
        var beforeNextTransaction: (() -> Unit)? = null
        val hooked = object : MarketSqlConnection by sql {
            override fun <T> transaction(block: () -> T): T {
                val callback = beforeNextTransaction; beforeNextTransaction = null
                callback?.invoke()
                return sql.transaction(block)
            }
        }
        MarketDatasetStore.open(hooked, dataset).use { store ->
            val initial = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
            MarketDatasetStore.open(JdbcMarketConnection(file), dataset).use { other ->
                beforeNextTransaction = {
                    assertTrue(ingest.ingest(other, listOf(frame(bar("u", "3"), receipt(0, 120, session = "B"))), initial.raw(), stamp(120)).committed)
                }
                val stale = ingest.ingest(store, listOf(frame(bar("u", "2"), receipt(0, 180, session = "C"))), initial.raw(), stamp(180))
                assertFalse(stale.committed); assertEquals(MarketStorageError.HISTORY_INCOMPLETE, stale.storageError)
                assertNull(store.readHighWater(IngestSessionId("C")))
                assertEquals(2L, sql.count("raw_receipts")); assertEquals(2L, sql.count("canonical_revisions"))
                assertTrue(store.verifyIntegrity().valid)
            }
        }
    }

    @Test fun `failure of read only coverage query rolls back already attempted append`() {
        val sql = JdbcMarketConnection(temp.resolve("query-failure.db"))
        var failCoverage = false
        val connection = sql
        val checked = object : MarketSqlConnection by connection {
            override fun query(sql: String, arguments: List<String?>): List<Map<String, String?>> {
                if (failCoverage && sql.contains("event_type IN")) throw IllegalStateException("INJECTED_QUERY_FAILURE")
                return connection.query(sql, arguments)
            }
        }
        MarketDatasetStore.open(checked, dataset).use { store ->
            val initial = ingest.ingest(store, listOf(frame(bar())), emptyList(), stamp(60))
            failCoverage = true
            val result = ingest.ingest(store, listOf(frame(bar("u", "3"), receipt(1, 120))), initial.raw(), stamp(120))
            failCoverage = false
            assertFalse(result.committed); assertEquals(MarketStorageError.SQL_FAILURE, result.storageError)
            assertEquals(1L, sql.count("raw_receipts")); assertEquals(1L, sql.count("canonical_revisions"))
            assertEquals(IngestSequence(0), store.readHighWater(IngestSessionId("A")))
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `bounded accepted context collection is defensively copied and immutable`() {
        val contexts = MutableList(MAX_BATCH_RECEIPTS) { receipt(it.toLong()) }
        val input = DatasetInputFrame("[]", contexts)
        contexts.clear()
        assertEquals(MAX_BATCH_RECEIPTS, input.contextCount); assertEquals(MAX_BATCH_RECEIPTS, input.contexts.size)
        assertFalse(input.contextLimitExceeded)
        assertThrows(UnsupportedOperationException::class.java) { (input.contexts as MutableList).clear() }
    }

    @Test fun `batch rejects oversized lazy contexts explicitly without reading them`() {
        var reads = 0
        val contexts = object : AbstractList<DatasetReceiptContext>() {
            override val size = Int.MAX_VALUE
            override fun get(index: Int): DatasetReceiptContext { reads++; error("Oversized contexts must not be read") }
        }
        val sql = JdbcMarketConnection(temp.resolve("context-limit.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val input = DatasetInputFrame("[]", contexts)
            val result = ingest.ingest(store, listOf(input), emptyList(), stamp(60))
            assertFalse(result.committed); assertEquals(DatasetIngestionReason.LIMIT_EXCEEDED, result.quarantine.single().reason)
            assertEquals(0, reads); assertEquals(0L, sql.count("ingest_sessions")); assertEquals(0L, sql.count("raw_receipts"))
        }
    }

    @Test fun `equal size different overflow payloads have stable bounded diagnostics without secrets`() {
        val sql = JdbcMarketConnection(temp.resolve("correlation.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            fun rejected(text: String) = ingest.ingest(store, List(129) { frame(text) }, emptyList(), stamp(60)).quarantine.single()
            val first = rejected("DO_NOT_ECHO_SECRET"); val other = rejected("DIFFERENT_SECRET")
            assertNotEquals(first.frameFingerprint, other.frameFingerprint)
            assertEquals(first, rejected("DO_NOT_ECHO_SECRET"))
            assertEquals(receipt().position, first.receipt); assertEquals(0, first.inputOrdinal)
            assertEquals(DatasetRejectedBatchSummary(129, 0, 128, 128 * "DO_NOT_ECHO_SECRET".length, true), first.batch)
            assertFalse(first.toString().contains("DO_NOT_ECHO_SECRET"))
            assertEquals(0L, sql.count("raw_receipts"))
        }
    }

    @Test fun `overflow diagnostic traversal is bounded for huge lazy batch and history`() {
        var frameReads = 0
        val input = frame("S".repeat(MAX_FRAME_CHARS + 1))
        val frames = object : AbstractList<DatasetInputFrame>() {
            override val size = Int.MAX_VALUE
            override fun get(index: Int): DatasetInputFrame { assertTrue(index < MAX_BATCH_FRAMES); frameReads++; return input }
        }
        val history = object : AbstractList<RawMarketEventEnvelope>() {
            override val size = Int.MAX_VALUE
            override fun get(index: Int): RawMarketEventEnvelope = error("Oversized history must not be traversed")
        }
        val sql = JdbcMarketConnection(temp.resolve("lazy-overflow.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val result = ingest.ingest(store, frames, history, stamp(60))
            assertFalse(result.committed); assertEquals(DatasetIngestionReason.LIMIT_EXCEEDED, result.quarantine.single().reason)
            assertTrue(frameReads <= MAX_BATCH_FRAMES + 1)
            assertEquals(DatasetRejectedBatchSummary(Int.MAX_VALUE, Int.MAX_VALUE, 128, MAX_FRAME_CHARS, true), result.quarantine.single().batch)
            assertEquals(0L, sql.count("raw_receipts")); assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `replay context bounds are checked before copying and accepted history is immutable`() {
        val oversized = object : AbstractList<RawMarketEventEnvelope>() {
            override val size = 513
            override fun get(index: Int): RawMarketEventEnvelope = error("Oversized replay context must not be read")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MarketReplayContext(oversized, stamp(60), DatasetSchemaVersion(1), CanonicalizationVersion(1))
        }
        val mutable = mutableListOf(event())
        val replay = MarketReplayContext(mutable, stamp(60), DatasetSchemaVersion(1), CanonicalizationVersion(1))
        mutable.clear()
        assertEquals(1, replay.priorEvidence.size)
        assertThrows(UnsupportedOperationException::class.java) { (replay.priorEvidence as MutableList).clear() }
    }

    @Test fun `unprovable large persisted prefix fails closed with bounded coverage result`() {
        val sql = JdbcMarketConnection(temp.resolve("large-history.db"))
        MarketDatasetStore.open(sql, dataset).use { store ->
            val evidence = (0L..512L).map { event(context = receipt(it, 60 + it)) }
            store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("A"), iexConfig.source)), evidence))
            val result = ingest.ingest(store, listOf(frame(bar(), receipt(513, 600))), emptyList(), stamp(600))
            assertFalse(result.committed); assertEquals(MarketStorageError.HISTORY_INCOMPLETE, result.storageError)
            assertEquals(513L, sql.count("raw_receipts")); assertEquals(0L, sql.count("canonical_revisions"))
            assertEquals(IngestSequence(512), store.readHighWater(IngestSessionId("A")))
            assertTrue(store.verifyIntegrity().valid)
        }
    }

    @Test fun `coverage queries are select only and do not mutate successful append state`() {
        val connection = JdbcMarketConnection(temp.resolve("readonly-query.db"))
        var coverageQueries = 0
        val checked = object : MarketSqlConnection by connection {
            override fun query(sql: String, arguments: List<String?>): List<Map<String, String?>> {
                if (!sql.contains("event_type IN") && !sql.contains("logical_id=?")) return connection.query(sql, arguments)
                assertTrue(sql.startsWith("SELECT "))
                val before = connection.query("SELECT total_changes() AS amount")
                val rows = connection.query(sql, arguments)
                assertEquals(before, connection.query("SELECT total_changes() AS amount"))
                coverageQueries++
                return rows
            }
        }
        MarketDatasetStore.open(checked, dataset).use { store ->
            val initial = twoRevisions(store)
            assertTrue(coverageQueries >= 2)
            assertEquals(MarketAppendResult(2, 0, 2, 0), initial.appendResult)
            assertEquals(2L, connection.count("raw_receipts")); assertTrue(store.verifyIntegrity().valid)
        }
    }
}
