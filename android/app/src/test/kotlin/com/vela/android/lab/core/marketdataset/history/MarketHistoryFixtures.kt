package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.bar
import com.vela.android.lab.core.marketdataset.ingestion.event
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.sqlite.SQLiteConfig

/** Host read source over a disposable file. The connection is opened by SQLite itself as read only. */
internal class JdbcReadSource(private val file: Path) : MarketSqlReadSource {
    val statements = mutableListOf<String>()
    var onQuery: ((String) -> Unit)? = null
    var busyTimeout = 5000
    var connections = 0
        private set
    var last: JdbcReadConnection? = null
        private set

    override fun exists(): Boolean = Files.exists(file)
    override fun connect(): MarketSqlReadConnection {
        connections++
        return JdbcReadConnection(file, this).also { last = it }
    }
}

internal class JdbcReadConnection(file: Path, private val source: JdbcReadSource) : MarketSqlReadConnection {
    val connection = DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}",
        SQLiteConfig().apply { setReadOnly(true) }.toProperties())

    init {
        connection.createStatement().use {
            it.execute("PRAGMA foreign_keys=ON"); it.execute("PRAGMA recursive_triggers=ON")
            it.execute("PRAGMA busy_timeout=${source.busyTimeout}")
        }
    }

    override fun query(sql: String, arguments: List<String?>): List<Map<String, String?>> {
        // Distinct texts only: a verified read runs many statements, and retaining each execution exhausts the test heap.
        if (sql !in source.statements) source.statements += sql
        source.onQuery?.invoke(sql)
        return connection.prepareStatement(sql).use { statement ->
            arguments.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add((1..rows.metaData.columnCount).associate { rows.metaData.getColumnLabel(it) to rows.getString(it) })
                    }
                }
            }
        }
    }

    override fun <T> readTransaction(block: () -> T): T = try {
        connection.createStatement().use { it.execute("BEGIN") }
        try {
            val result = block()
            connection.createStatement().use { it.execute("COMMIT") }
            result
        } catch (failure: Throwable) {
            try { connection.createStatement().use { it.execute("ROLLBACK") } } catch (rollback: Throwable) { failure.addSuppressed(rollback) }
            throw failure
        }
    } catch (failure: SQLException) {
        if ((failure.errorCode and 255) in listOf(5, 6)) throw MarketStorageException(MarketStorageError.SQL_BUSY)
        throw failure
    }

    override fun close() = connection.close()
}

internal val historyDataset = DatasetId("3a6-disposable")

internal fun minuteText(minute: Long): String = Instant.ofEpochSecond(minute * 60).toString()

/**
 * One disposable dataset written only through the validated ingestor. Every write supplies the stored evidence of its
 * minute and is evaluated at a covering cutoff.
 */
internal class HistoryRig(directory: Path, name: String, dataset: DatasetId = historyDataset) : AutoCloseable {
    val file: Path = directory.resolve("$name.db")
    val sql = JdbcMarketConnection(file)
    val store = MarketDatasetStore.open(sql, dataset)
    val source = JdbcReadSource(file)
    private val readers = mutableListOf<MarketDatasetReader>()
    private val next = mutableMapOf<String, Long>()
    val written = mutableListOf<RawMarketEventEnvelope>()

    fun nextSequence(session: String) = next.getOrDefault(session, 0L)

    fun attempt(text: String, at: Long, session: String = "A", nanos: Int = 0, received: MarketTimestamp? = null,
        config: DatasetAdapterConfig = iexConfig): DatasetBatchResult {
        val available = stamp(at, nanos)
        val sequence = nextSequence(session)
        val context = DatasetReceiptContext(IngestPosition(IngestSessionId(session), IngestSequence(sequence)),
            received ?: available, available, 0)
        val incoming = event(text, context, config)
        val history = written.filter { it.instrument == incoming.instrument && it.source == incoming.source &&
            it.eventTime == incoming.eventTime && it.payload is RawMarketPayload.Bar }
        val cutoff = (history + incoming).maxOf { it.availableAt }
        val result = OfflineDatasetBatchIngestor(config).ingest(store, listOf(frame(text, context)), history, cutoff)
        if (result.committed) { next[session] = sequence + 1; written += incoming }
        return result
    }

    fun write(text: String, at: Long, session: String = "A", nanos: Int = 0, received: MarketTimestamp? = null,
        config: DatasetAdapterConfig = iexConfig): RawMarketEventEnvelope {
        val result = attempt(text, at, session, nanos, received, config)
        assertTrue(result.committed, "${result.storageError} ${result.quarantine.map { it.reason }}")
        return written.last()
    }

    fun original(minute: Long = 0, close: String = "2.00", at: Long = (minute + 1) * 60, session: String = "A") =
        write(bar("b", close, time = minuteText(minute)), at, session)

    fun update(minute: Long = 0, close: String = "3", at: Long, session: String = "A") =
        write(bar("u", close, time = minuteText(minute)), at, session)

    fun open(datasetId: DatasetId = historyDataset): MarketDatasetReader {
        val opened = MarketDatasetReader.open(source, datasetId)
        return (opened as MarketReaderOpen.Opened).reader.also { readers += it }
    }

    fun repository(limits: HistoryLimits = HistoryLimits()) = MarketHistoryRepository(open(), limits)

    fun dump() = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }

    override fun close() { readers.forEach { it.close() }; store.close() }
}

internal fun request(cutoff: MarketTimestamp = stamp(1_000_000), from: MarketTimestamp = stamp(0),
    to: MarketTimestamp = stamp(36_000), instruments: Set<MarketInstrumentIdentity>? = null,
    sources: Set<MarketSourceIdentity> = setOf(iexConfig.source)) = SnapshotRequest(sources, instruments,
    MarketTimeRange(from, to), cutoff, QualityPolicyVersion(2), DatasetSchemaVersion(1), ParserVersion(1),
    CanonicalizationVersion(1))

/**
 * One change from outside the application: direct SQL on the disposable file with the table's triggers removed and
 * restored, and foreign keys and column checks off. Returns the number of changed rows.
 */
internal fun HistoryRig.damage(table: String, statement: String): Int =
    DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}").use { connection ->
        val triggers = MarketDatasetSchema.triggers.filter { it.value.contains(" ON $table ") }
        connection.createStatement().use { s ->
            s.execute("PRAGMA foreign_keys=OFF"); s.execute("PRAGMA ignore_check_constraints=ON")
            triggers.keys.forEach { s.execute("DROP TRIGGER $it") }
            try { s.executeUpdate(statement) } finally { triggers.values.forEach { s.execute(it) } }
        }
    }

/** Whether a read presented an answer as usable: complete, or a part of one. */
internal fun HistoryResult<*>.answered(): Boolean = this is HistoryResult.Complete<*> || this is HistoryResult.Partial<*>

/** What a paged read delivered, the last continuation it used, and the result that ended it unless an explicit last page. */
internal class FollowedPages<T>(val items: List<T>, val pages: Int, val failure: HistoryResult<*>?,
    val lastCursor: HistoryCursor?)

/**
 * Follows a paged read to its end. Always bounded: it fails with a message when a continuation repeats an earlier one,
 * which is a traversal that does not advance, or when more than maxPages pages are needed.
 */
internal fun <T> followPages(what: String, maxPages: Int, read: (HistoryCursor?) -> HistoryResult<HistoryPage<T>>): FollowedPages<T> {
    val items = mutableListOf<T>()
    val seen = HashSet<HistoryCursor>()
    var cursor: HistoryCursor? = null
    for (page in 1..maxPages) {
        when (val result = read(cursor)) {
            is HistoryResult.Partial -> {
                items += result.value.items
                assertTrue(seen.add(result.next), "$what: the cursor did not advance at page $page: ${result.next}")
                cursor = result.next
            }
            is HistoryResult.Complete -> return FollowedPages(items + result.value.items, page, null, cursor)
            else -> return FollowedPages(items, page, result, cursor)
        }
    }
    return fail("$what: the pages did not end within $maxPages pages; ${items.size} items delivered")
}

internal fun <T> HistoryResult<T>.value(): T {
    assertTrue(this is HistoryResult.Complete, "expected a complete result: $this")
    return (this as HistoryResult.Complete<T>).value
}

internal fun HistoryResult<*>.findings(): List<IntegrityFinding> {
    assertTrue(this is HistoryResult.IntegrityFailure, "expected an integrity failure: $this")
    return (this as HistoryResult.IntegrityFailure).findings
}

internal fun HistoryResult<*>.assertUnavailable(reason: HistoryUnavailableReason) =
    assertEquals(HistoryResult.Unavailable(reason), this)

/** Close prices of one minute, in revision order. */
internal fun List<CanonicalMarketBar>.closes(): List<String> = map { it.close.toString() }
