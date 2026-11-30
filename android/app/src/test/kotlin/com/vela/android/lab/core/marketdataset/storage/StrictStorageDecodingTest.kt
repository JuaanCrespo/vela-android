package com.vela.android.lab.core.marketdataset.storage

import com.vela.android.lab.core.marketdataset.domain.*
import java.nio.file.Path
import java.sql.DriverManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.7, audit finding N13: the writing store reads stored values as strictly as the history reader. A BLOB identity,
 * malformed UTF-8, a wrong storage class or an oversized text is a data integrity failure, never a converted value.
 */
class StrictStorageDecodingTest {
    @TempDir lateinit var temp: Path
    private val stores = mutableListOf<MarketDatasetStore>()
    private var number = 0

    @AfterEach fun close() = stores.forEach { it.close() }

    private class Rig(val file: Path, val sql: JdbcMarketConnection, val store: MarketDatasetStore) {
        val first = storageEvent(0)
        val second = storageBar(storageEvent(1).let { quote ->
            quote.copy(payload = RawMarketPayload.Bar(RawMarketDecimal("1.0"), RawMarketDecimal("2"), RawMarketDecimal("1"),
                RawMarketDecimal("2.0"), null))
        })
        fun outside(table: String, statement: String): Int =
            DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}").use { connection ->
                val triggers = MarketDatasetSchema.triggers.filter { it.value.contains(" ON $table ") }
                connection.createStatement().use { s ->
                    s.execute("PRAGMA foreign_keys=OFF"); s.execute("PRAGMA ignore_check_constraints=ON")
                    triggers.keys.forEach { s.execute("DROP TRIGGER $it") }
                    try { s.executeUpdate(statement) } finally { triggers.values.forEach { s.execute(it) } }
                }
            }
    }

    /** One quote and one bar with its revision, written normally. */
    private fun rig(): Rig {
        val file = temp.resolve("strict-${number++}.db")
        val sql = JdbcMarketConnection(file)
        val store = MarketDatasetStore.open(sql, storageDataset).also { stores += it }
        val rig = Rig(file, sql, store)
        val bar = storageEvent(1).copy(payload = RawMarketPayload.Bar(RawMarketDecimal("1.0"), RawMarketDecimal("2"),
            RawMarketDecimal("1"), RawMarketDecimal("2.0"), null))
        store.append(MarketAppendBatch(listOf(registration()), listOf(rig.first, bar), listOf(storageBar(bar))))
        assertTrue(store.verifyIntegrity().valid)
        return rig
    }

    private val session = IngestSessionId("A")

    private fun issues(rig: Rig) = rig.store.verifyIntegrity().issues.map { it.reason }

    @Test fun `N13 reproduction an identity column stored as a blob is never verified as valid`() {
        for (column in listOf("canonical_symbol", "provider_symbol", "provider", "feed", "source_class", "asset_class",
            "instrument_fp", "content_fp", "receipt_fp", "event_type", "bid")) {
            val rig = rig()
            assertEquals(1, rig.outside("raw_receipts",
                "UPDATE raw_receipts SET $column=CAST($column AS BLOB) WHERE sequence=0"), column)
            val found = issues(rig)
            assertTrue("STORAGE_CLASS" in found && "RAW_CONTENT_OR_IDENTITY" in found, "$column $found")
            storeError(MarketStorageError.DATA_INTEGRITY_ERROR) { rig.store.readReceipt(IngestPosition(session, IngestSequence(0))) }
        }
    }

    @Test fun `a blob in any identity column of any evidence table is reported`() {
        val columns = mapOf("ingest_sessions" to listOf("session_id", "provider", "feed", "source_class"),
            "session_high_water" to listOf("session_id"), "raw_receipts" to listOf("session_id"),
            "canonical_revisions" to listOf("revision_id", "logical_id", "canonical_symbol", "close_value", "content_fp"),
            "bar_lineage" to listOf("revision_id", "session_id", "content_fp"),
            "bar_quality_flags" to listOf("revision_id", "flag"),
            "market_metadata" to listOf("format", "dataset_id", "schema_fingerprint"))
        var cases = 0
        for ((table, names) in columns) for (column in names) {
            val rig = rig()
            assertTrue(rig.outside(table, "UPDATE $table SET $column=CAST($column AS BLOB)") > 0, "$table.$column")
            val report = rig.store.verifyIntegrity()
            assertFalse(report.valid, "$table.$column ${report.issues}")
            cases++
        }
        assertEquals(columns.values.sumOf { it.size }, cases)
    }

    @Test fun `a session identity disguised as a blob blocks writing and reading of that session`() {
        for (table in listOf("ingest_sessions", "session_high_water", "raw_receipts")) {
            val rig = rig()
            rig.outside(table, "UPDATE $table SET session_id=CAST(session_id AS BLOB)")
            val before = JdbcMarketConnection(rig.file).use { it.count("raw_receipts") }
            storeError(MarketStorageError.DATA_INTEGRITY_ERROR) { rig.store.readHighWater(session) }
            storeError(MarketStorageError.DATA_INTEGRITY_ERROR) {
                rig.store.append(MarketAppendBatch(listOf(registration()), listOf(storageEvent(2))))
            }
            assertEquals(before, JdbcMarketConnection(rig.file).use { it.count("raw_receipts") }, table)
        }
    }

    @Test fun `bytes that are not UTF-8 are reported and never replaced`() {
        for (bytes in listOf("535059FF", "5350C3", "53EDA080", "53C0AF")) {
            val rig = rig()
            assertEquals(1, rig.outside("raw_receipts",
                "UPDATE raw_receipts SET provider_symbol=CAST(X'$bytes' AS TEXT) WHERE sequence=0"))
            assertTrue("RAW_CONTENT_OR_IDENTITY" in issues(rig), "$bytes ${issues(rig)}")
            storeError(MarketStorageError.DATA_INTEGRITY_ERROR) { rig.store.readReceipt(IngestPosition(session, IngestSequence(0))) }
        }
    }

    @Test fun `legitimate Unicode, a stored replacement character and the longest text read back unchanged`() {
        for ((index, symbol) in listOf("SPÝ", "A�B", "X😀", "é").withIndex()) {
            val file = temp.resolve("unicode-$index.db")
            val store = MarketDatasetStore.open(JdbcMarketConnection(file), storageDataset).also { stores += it }
            val quote = storageEvent(0, session = "S-$symbol")
            val event = quote.copy(instrument = quote.instrument.copy(canonicalSymbol = CanonicalMarketSymbol(symbol),
                providerSymbol = ProviderMarketSymbol(symbol)))
            store.append(MarketAppendBatch(listOf(registration(event)), listOf(event)))
            assertEquals(event, store.readReceipt(event.ingestPosition), symbol)
            assertTrue(store.verifyIntegrity().valid, symbol)
        }
        // Exact decimal text, including trailing zeros and many digits.
        val rig = rig()
        val long = storageEvent(2, bid = "0.1000000000000000000000000001000")
        rig.store.append(MarketAppendBatch(listOf(registration()), listOf(long)))
        assertEquals("0.1000000000000000000000000001000",
            (rig.store.readReceipt(long.ingestPosition)!!.payload as RawMarketPayload.Quote).bid.text)
    }

    @Test fun `oversized text and numbers of another storage class are refused`() {
        val oversized = rig()
        oversized.outside("raw_receipts",
            "UPDATE raw_receipts SET provider_event_id=replace(hex(zeroblob(32769)),'00','ab') WHERE sequence=0")
        assertFalse(oversized.store.verifyIntegrity().valid)
        storeError(MarketStorageError.DATA_INTEGRITY_ERROR) { oversized.store.readReceipt(IngestPosition(session, IngestSequence(0))) }
        for (change in listOf("event_sec=0.5", "event_nano='7'||'x'", "available_sec=CAST(available_sec AS BLOB)",
            "sequence=0.0e0+0.25", "parser_version='one'", "trade_count=1.5")) {
            val rig = rig()
            assertEquals(1, rig.outside("raw_receipts", "UPDATE raw_receipts SET $change WHERE sequence=0"), change)
            val report = rig.store.verifyIntegrity()
            assertTrue(report.issues.any { it.reason == "STORAGE_CLASS" }, "$change ${report.issues}")
            storeError(MarketStorageError.DATA_INTEGRITY_ERROR) { rig.store.readHighWater(session).let {
                rig.store.readReceipt(IngestPosition(session, IngestSequence(0))) ?: throw MarketStorageException(
                    MarketStorageError.DATA_INTEGRITY_ERROR)
            } }
        }
    }

    @Test fun `a receipt filed under another source than its session is reported`() {
        val rig = rig()
        rig.outside("ingest_sessions", "UPDATE ingest_sessions SET feed='TEST'")
        val found = issues(rig)
        assertTrue("SOURCE_OWNERSHIP" in found && "FOREIGN_KEY" in found, "$found")
    }
}
