package com.vela.android.lab.core.marketdataset.runtime.phase3a7

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.vela.android.lab.core.marketdataset.android.AndroidMarketReadSource
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * PREPARED, not run: the read only adapter against Android SQLite, on disposable V1 and V2 databases in the test's own
 * directory. A pass of the earlier storage runtime does not cover these paths.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase3a7StorageRuntimeTest {
    private lateinit var sandbox: Phase3a7Sandbox
    private val closeables = mutableListOf<AutoCloseable>()

    @Before fun prepare() { sandbox = Phase3a7Sandbox() }

    @After fun clean() {
        closeables.asReversed().forEach { it.close() }
        sandbox.close()
    }

    private fun writeV1(file: File, minutes: Int = 3): MarketDatasetStore {
        val store = AndroidMarketDatasetDatabase.open(sandbox.databaseContext(file), Phase3a7Fixtures.dataset)
        closeables += store
        val ingestor = OfflineDatasetBatchIngestor(Phase3a7Fixtures.config)
        repeat(minutes) { minute ->
            val second = (minute + 1) * 60L
            val context = DatasetReceiptContext(IngestPosition(IngestSessionId("V1"), IngestSequence(minute.toLong())),
                Phase3a7Fixtures.time(second), Phase3a7Fixtures.time(second), 0)
            val result = ingestor.ingest(store, listOf(DatasetInputFrame(Phase3a7Fixtures.bar(minute.toLong()),
                listOf(context))), emptyList(), Phase3a7Fixtures.time(second))
            assertTrue("${result.storageError} ${result.quarantine}", result.committed)
        }
        return store
    }

    private fun repository(source: MarketSqlReadSource): MarketHistoryRepository {
        val opened = MarketDatasetReader.open(source, Phase3a7Fixtures.dataset)
        assertTrue("$opened", opened is MarketReaderOpen.Opened)
        val reader = (opened as MarketReaderOpen.Opened).reader
        closeables += reader
        return MarketHistoryRepository(reader)
    }

    private fun request() = SnapshotRequest(setOf(Phase3a7Fixtures.source), null,
        MarketTimeRange(Phase3a7Fixtures.time(0), Phase3a7Fixtures.time(36_000)), Phase3a7Fixtures.time(1_000_000),
        QualityPolicyVersion(5), DatasetSchemaVersion(1), ParserVersion(1), CanonicalizationVersion(1))

    /** Direct changes from outside, on a writable handle of the disposable file. */
    private fun outside(file: File, table: String, statement: String) {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            val triggers = MarketDatasetSchema.triggers.filter { it.value.contains(" ON $table ") }
            // A PRAGMA goes through rawQuery: execSQL refuses a statement that returns a row.
            db.rawQuery("PRAGMA ignore_check_constraints=ON", null).use { it.moveToFirst() }
            triggers.keys.forEach { db.execSQL("DROP TRIGGER $it") }
            try { db.execSQL(statement) } finally { triggers.values.forEach { db.execSQL(it) } }
        }
    }

    @Test fun a_missingPathIsNeverCreated() {
        val missing = sandbox.file("absent.db")
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.MISSING),
            MarketDatasetReader.open(AndroidMarketReadSource(missing), Phase3a7Fixtures.dataset))
        assertFalse(missing.exists())
        assertThrows(MarketStorageException::class.java) { AndroidMarketReadSource(missing).connect() }
        assertFalse(missing.exists())
    }

    @Test fun b_historyReadsAndDigestsMatchWhatWasWritten() {
        val file = sandbox.file("v1.db")
        writeV1(file, 40)
        val repository = repository(AndroidMarketReadSource(file))
        val captured = (repository.capture(request()) as HistoryResult.Complete).value
        assertEquals(40, captured.bars.size)
        assertEquals("1.00", (captured.evidence.first().payload as RawMarketPayload.Bar).open.text)
        val pages = repository.verified { context ->
            var cursor: HistoryCursor? = null
            var count = 0
            repeat(100) {
                when (val page = context.barHistory(captured.snapshot.spec, cursor, 7)) {
                    is HistoryResult.Partial -> { count += page.value.items.size; cursor = page.next }
                    is HistoryResult.Complete -> return@verified count + page.value.items.size
                    else -> fail("$page")
                }
            }
            -1
        }
        assertEquals(HistoryResult.Complete(40), pages)
        val sweep = SemanticIntegritySweep((MarketDatasetReader.open(AndroidMarketReadSource(file),
            Phase3a7Fixtures.dataset) as MarketReaderOpen.Opened).reader.also { closeables += it }).run(1_000)
        assertEquals(SweepStatus.CLEAN, (sweep as HistoryResult.Complete).value.status)
    }

    @Test fun c_theReadConnectionRefusesEveryWrite() {
        val file = sandbox.file("v1-readonly.db")
        writeV1(file)
        val connection = AndroidMarketReadSource(file).connect().also { closeables += it }
        for (statement in listOf("INSERT INTO ingest_sessions VALUES('x','ALPACA','TEST','SYNTHETIC')",
            "UPDATE raw_receipts SET sequence=9", "DELETE FROM raw_receipts", "CREATE TABLE t(x)")) {
            assertThrows(MarketStorageException::class.java) { connection.query(statement) }
        }
        val field = connection.javaClass.getDeclaredField("db").apply { isAccessible = true }
        val db = field.get(connection) as SQLiteDatabase
        assertTrue(db.isReadOnly)
        assertThrows(Exception::class.java) { db.execSQL("DELETE FROM raw_receipts") }
    }

    @Test fun d_storedTextIsDecodedStrictlyOnAndroid() {
        for ((index, change) in listOf("canonical_symbol=CAST(canonical_symbol AS BLOB)",
            "provider_symbol=CAST(X'46414BFF' AS TEXT)", "event_sec=0.5").withIndex()) {
            val file = sandbox.file("strict-$index.db")
            val store = writeV1(file)
            outside(file, "raw_receipts", "UPDATE raw_receipts SET $change WHERE sequence=0")
            val result = repository(AndroidMarketReadSource(file)).capture(request())
            assertTrue("$change $result", result is HistoryResult.IntegrityFailure)
            assertFalse(change, store.verifyIntegrity().valid)
        }
        val file = sandbox.file("replacement.db")
        writeV1(file)
        outside(file, "ingest_sessions", "INSERT INTO ingest_sessions VALUES('A�','ALPACA','TEST','SYNTHETIC')")
        outside(file, "session_high_water", "INSERT INTO session_high_water VALUES('A�',NULL)")
        val listed = repository(AndroidMarketReadSource(file)).sessions()
        assertTrue("$listed", listed is HistoryResult.Complete &&
            listed.value.items.any { it.session.value == "A�" })
    }

    @Test fun e_textAtTheBoundIsReadWholeOrRefusedNeverTruncated() {
        val file = sandbox.file("large.db")
        writeV1(file)
        val bound = "x".repeat(ExactColumns.MAX_TEXT_BYTES)
        outside(file, "ingest_sessions", "INSERT INTO ingest_sessions VALUES('$bound','ALPACA','TEST','SYNTHETIC')")
        outside(file, "session_high_water", "INSERT INTO session_high_water VALUES('$bound',NULL)")
        val result = repository(AndroidMarketReadSource(file)).sessions()
        // A cursor window too small for the row must surface as a typed failure.
        assertTrue("$result", (result is HistoryResult.Complete && result.value.items.any { it.session.value == bound }) ||
            result is HistoryResult.Unavailable || result is HistoryResult.IntegrityFailure)
    }

    @Test fun f_oneReadTransactionSeesOneStateWhileAWriterAttemptsToCommit() {
        val file = sandbox.file("isolation.db")
        val store = writeV1(file)
        val connection = AndroidMarketReadSource(file).connect().also { closeables += it }
        val inside = CountDownLatch(1)
        val written = CountDownLatch(1)
        var outcome: Any? = null
        val writer = thread {
            inside.await(10, TimeUnit.SECONDS)
            outcome = try {
                store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("W"), Phase3a7Fixtures.source))))
            } catch (failure: MarketStorageException) { failure.code }
            written.countDown()
        }
        fun sessions() = connection.query("SELECT COUNT(*) AS amount FROM ingest_sessions").single()["amount"]
        val seen = connection.readTransaction {
            val first = sessions()
            inside.countDown()
            written.await(15, TimeUnit.SECONDS)
            first to sessions()
        }
        writer.join(20_000)
        assertEquals("the transaction saw two states", seen.first, seen.second)
        println("PHASE_3A7_READ_ISOLATION writerOutcome=$outcome before=${seen.first} after=${sessions()}")
        assertTrue("$outcome", outcome == MarketStorageError.SQL_BUSY || outcome is MarketAppendResult)
    }

    @Test fun g_aV2DatasetOpensAuditsAndRefusesTheV1Reader() {
        Phase3a7Dataset(sandbox, "v2").use { rig ->
            rig.create()
            val opened = rig.reader()
            assertTrue("$opened", opened is MarketReaderOpen.Opened)
            val reader = (opened as MarketReaderOpen.Opened).reader.also { closeables += it }
            val sessions = MarketHistoryRepository(reader).sessions()
            assertTrue("$sessions", sessions is HistoryResult.Complete)
            assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.UNSUPPORTED_SCHEMA),
                MarketDatasetReader.open(AndroidMarketReadSource(rig.database), Phase3a7Fixtures.dataset))
        }
    }
}
