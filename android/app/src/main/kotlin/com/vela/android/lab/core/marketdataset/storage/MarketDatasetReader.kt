package com.vela.android.lab.core.marketdataset.storage

import com.vela.android.lab.core.marketdataset.domain.*
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Query-only SQL boundary: no statement execution and no write transaction. Whether SQLite itself also refuses
 * writes depends on how an implementation opens its connection; this interface alone does not guarantee it.
 */
internal interface MarketSqlReadConnection : AutoCloseable {
    fun query(sql: String, arguments: List<String?> = emptyList()): List<Map<String, String?>>
    /** One consistent read transaction: every query inside observes the same committed state. */
    fun <T> readTransaction(block: () -> T): T
}

/** exists() creates nothing. connect() is called only after exists() returned true and must not create either. */
internal interface MarketSqlReadSource {
    fun exists(): Boolean
    fun connect(): MarketSqlReadConnection
}

/** UNTRUSTED: the dataset opens but a trust gate refused the state a read saw. */
enum class MarketReaderFailure { MISSING, UNSUPPORTED_SCHEMA, INCOMPATIBLE_SCHEMA, WRONG_DATASET, BUSY, FAILURE, CLOSED, UNTRUSTED }

/** Why a dataset that opens cannot be answered from. Only datasets read through a trust gate report one. */
enum class MarketTrustFailure {
    /** The stored history ends before the state the trusted reference holds. */
    ROLLED_BACK,
    /** Rows the trusted history accounts for are not stored. */
    EVIDENCE_MISSING,
    /** Stored rows, or rows nothing accounts for, differ from the trusted history. */
    EVIDENCE_ALTERED,
    /** The reference is missing, unreadable, older than the data or of another dataset: nothing can be checked. */
    UNVERIFIABLE,
    /** A write is recorded as pending: what is stored is unresolved. */
    RECONCILIATION_REQUIRED,
}

sealed class MarketReaderOpen {
    data class Opened(val reader: MarketDatasetReader) : MarketReaderOpen()
    data class Unavailable(val reason: MarketReaderFailure) : MarketReaderOpen()
}

sealed class MarketRead<out T> {
    data class Success<T>(val value: T) : MarketRead<T>()
    data class Failed(val reason: MarketReaderFailure, val trust: MarketTrustFailure? = null) : MarketRead<Nothing>()
}

/**
 * What a trust gate established about the state one read transaction sees: its generation, the verified chain head of
 * every generation up to it, and whether the dataset holds natively collected evidence.
 */
internal class MarketTrustAttestation(val generation: Long, private val heads: (Long) -> MarketFingerprint?,
    val nativeEvidence: Boolean) {
    /** null: no such generation in the verified history. */
    fun headAt(generation: Long): MarketFingerprint? = heads(generation)
}

internal fun interface MarketReadGate {
    /** Runs inside the read transaction, before anything is selected. Throws [MarketTrustException] to refuse. */
    fun admit(query: (String, List<String?>) -> List<Map<String, String?>>): MarketTrustAttestation
}

internal class MarketTrustException(val failure: MarketTrustFailure, val detail: String) :
    IllegalStateException("${failure.name}:$detail")

/** Exact stored identity columns of one series. Equality is binary text equality, as in storage. */
data class StoredSeriesKey(val provider: String, val feed: String, val sourceClass: String, val assetClass: String,
    val canonicalSymbol: String, val providerSymbol: String) {
    /** null when the stored columns are not a valid domain identity, or could not be read exactly. */
    fun identity(): Pair<MarketInstrumentIdentity, MarketSourceIdentity>? = try {
        val source = MarketSourceIdentity(MarketProviderId(provider), MarketFeedId(feed), MarketSourceClass.valueOf(sourceClass))
        MarketInstrumentIdentity(DatasetAssetClass.valueOf(assetClass), source.provider, source.feed,
            CanonicalMarketSymbol(canonicalSymbol), ProviderMarketSymbol(providerSymbol)) to source
    } catch (_: IllegalArgumentException) { null }

    companion object {
        fun of(instrument: MarketInstrumentIdentity, source: MarketSourceIdentity) = StoredSeriesKey(source.provider.code,
            source.feed.code, source.sourceClass.name, instrument.assetClass.name, instrument.canonicalSymbol.value,
            instrument.providerSymbol.value)
    }
}

/** One series and one event instant, taken from bar receipts. */
data class StoredMinuteKey(val series: StoredSeriesKey, val eventSecond: Long, val eventNano: Long)

data class StoredReceiptPosition(val sessionId: String, val sequence: Long)

/**
 * source == null: unreadable identity. recorded == false: the session has no high-water row. textIdentity == false: the
 * identifier is not text that reads back as exactly its stored bytes; sessionId is then empty and addresses nothing.
 * readableHighWater == false: the high-water row holds a value that cannot be read exactly.
 */
data class StoredSessionRow(val sessionId: String, val source: MarketSourceIdentity?, val highWater: Long?,
    val recorded: Boolean, val textIdentity: Boolean, val readableHighWater: Boolean)

/**
 * mistyped: some receipt of the session stores its sequence, or inside the counted prefix one of its times, with the
 * wrong storage class. Range conditions pass over such a row without saying so.
 */
data class StoredPrefix(val count: Long, val first: Long?, val last: Long?, val mistyped: Boolean) {
    /** Exactly the receipts 0..through are present and each of them can be placed. */
    fun intact(through: Long): Boolean = !mistyped && first == 0L && last == through && count - 1 == through
}

/** event == null: the row cannot be read exactly or rehydrated; only safe identifiers remain. */
data class StoredReceiptRow(val sessionId: String, val sequence: Long?, val contentFingerprint: String?,
    val event: RawMarketEventEnvelope?)

data class StoredLineageRow(val sessionId: String, val sequence: Long?, val contentFingerprint: String?,
    val parserVersion: Long?, val schemaVersion: Long?, val receipt: StoredReceiptRow?)

/**
 * Stored columns of one revision. bar == null: the row, its lineage or its flags do not read back or rehydrate to a
 * valid revision. readable == false: a column of the row itself cannot be read exactly, so it cannot position a page.
 */
data class StoredRevisionRow(
    val revisionId: String, val logicalId: String, val series: StoredSeriesKey, val intervalSeconds: Long?,
    val startSecond: Long?, val startNano: Long?, val number: Long?, val schemaVersion: Long?, val canonicalVersion: Long?,
    val contentFingerprint: String?, val previousContentFingerprint: String?, val availableAt: MarketTimestamp?,
    val receivedAt: MarketTimestamp?, val values: List<String?>, val lineage: List<StoredLineageRow>,
    val lineageTruncated: Boolean, val bar: CanonicalMarketBar?, val readable: Boolean,
)

data class StoredRevisionGroup(val logicalId: String, val schemaVersion: Long, val canonicalVersion: Long)

/** revisionId breaks ties that only damaged rows can create, so no row can fall between two pages. */
data class StoredRevisionPosition(val startSecond: Long, val startNano: Long, val intervalSeconds: Long, val number: Long,
    val revisionId: String)

/** Row counts of every evidence table. Tables are append only, so equal counts mean nothing was added. */
data class MarketTableCounts(val sessions: Long, val highWaterRows: Long, val receipts: Long, val revisions: Long,
    val lineage: Long, val flags: Long)

/**
 * One state of a dataset as one connection sees it. dataVersion is SQLite's counter of changes committed by other
 * connections, so it also moves when content changes without changing a count. Comparable only on that connection.
 */
data class StoredBoundary(val counts: MarketTableCounts, val dataVersion: Long)

/**
 * One item of a traversal. The traversal resumes after the stored values of the row named by [anchor], whatever
 * their storage class, so a malformed value can neither repeat a page nor hide what follows it.
 */
internal data class Anchored<out T>(val anchor: Long, val item: T)

/**
 * Reads stored values without letting a driver convert them. Text arrives as the hexadecimal form of its stored bytes
 * and is decoded strictly, so bytes that are not valid UTF-8 are reported instead of being replaced. A value of the
 * wrong storage class, or text longer than the bound, is reported without being loaded. Valid text, including a stored
 * U+FFFD, reads back unchanged; nothing is normalized.
 */
internal object ExactColumns {
    /** Longest stored text read, in bytes: above the published frame bound of 16384 characters in UTF-8. */
    const val MAX_TEXT_BYTES = 65_536
    private const val UNREADABLE = "!"
    private const val TEXT = 'x'

    class Column(val name: String, val integer: Boolean)

    /** values holds null for every column named in unreadable. */
    class Row(val values: Map<String, String?>, val unreadable: Set<String>) {
        val readable: Boolean get() = unreadable.isEmpty()
    }

    /** A select list under the stored names. Callers must qualify those names when they order or group by them. */
    fun selectList(columns: List<Column>, table: String, prefix: String = ""): String = columns.joinToString(",") { column ->
        val stored = "$table.${column.name}"
        val value = if (column.integer) "CASE WHEN typeof($stored) IN ('integer','null') THEN $stored ELSE '$UNREADABLE' END"
        else "CASE WHEN $stored IS NULL THEN NULL WHEN typeof($stored)='text' AND length(CAST($stored AS BLOB))" +
            "<=$MAX_TEXT_BYTES THEN '$TEXT'||hex($stored) ELSE '$UNREADABLE' END"
        "$value AS $prefix${column.name}"
    }

    fun read(columns: List<Column>, row: Map<String, String?>, prefix: String = ""): Row {
        val values = LinkedHashMap<String, String?>()
        val unreadable = HashSet<String>()
        for (column in columns) {
            val raw = row[prefix + column.name]
            val value = when {
                raw == null -> null
                raw == UNREADABLE -> null.also { unreadable.add(column.name) }
                column.integer -> raw
                else -> text(raw) ?: null.also { unreadable.add(column.name) }
            }
            values[column.name] = value
        }
        return Row(values, unreadable)
    }

    private fun text(encoded: String): String? {
        if (encoded.isEmpty() || encoded[0] != TEXT || encoded.length % 2 == 0) return null
        val bytes = ByteArray((encoded.length - 1) / 2)
        for (index in bytes.indices) {
            val high = Character.digit(encoded[1 + index * 2], 16)
            val low = Character.digit(encoded[2 + index * 2], 16)
            if (high < 0 || low < 0) return null
            bytes[index] = (high * 16 + low).toByte()
        }
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) { null }
    }
}

/**
 * Explicitly opened read access to one dataset: typed, bounded reads only. No append, schema creation, repair or
 * caller supplied SQL. The caller closes it.
 */
class MarketDatasetReader private constructor(private val sql: MarketSqlReadConnection, val datasetId: DatasetId,
    private val format: MarketStorageFormat, private val gate: MarketReadGate?) : AutoCloseable {
    private var closed = false

    companion object {
        internal fun open(source: MarketSqlReadSource, datasetId: DatasetId): MarketReaderOpen =
            open(source, datasetId, MarketStorageFormat.V1, null)

        /**
         * Opening checks the format and the identity only. A gate judges the state each later read sees, inside that
         * read's transaction.
         */
        internal fun open(source: MarketSqlReadSource, datasetId: DatasetId, format: MarketStorageFormat,
            gate: MarketReadGate?): MarketReaderOpen {
            val reader = try {
                if (!source.exists()) return MarketReaderOpen.Unavailable(MarketReaderFailure.MISSING)
                MarketDatasetReader(source.connect(), datasetId, format, gate)
            } catch (failure: MarketStorageException) { return MarketReaderOpen.Unavailable(reasonFor(failure.code)) }
            catch (_: Exception) { return MarketReaderOpen.Unavailable(MarketReaderFailure.FAILURE) }
            return when (val probe = reader.run(gated = false) { }) {
                is MarketRead.Success -> MarketReaderOpen.Opened(reader)
                is MarketRead.Failed -> { reader.close(); MarketReaderOpen.Unavailable(probe.reason) }
            }
        }

        private fun reasonFor(code: MarketStorageError) = when (code) {
            MarketStorageError.UNSUPPORTED_SCHEMA -> MarketReaderFailure.UNSUPPORTED_SCHEMA
            MarketStorageError.INCOMPATIBLE_SCHEMA -> MarketReaderFailure.INCOMPATIBLE_SCHEMA
            MarketStorageError.WRONG_DATASET -> MarketReaderFailure.WRONG_DATASET
            MarketStorageError.SQL_BUSY -> MarketReaderFailure.BUSY
            MarketStorageError.CLOSED -> MarketReaderFailure.CLOSED
            else -> MarketReaderFailure.FAILURE
        }
    }

    /**
     * Runs block inside one read transaction, after verifying the schema and the dataset identity. Internal: the view
     * returns stored rows selected by their values, which is not a historical answer. Only the history package, whose
     * public reads verify their scope first, uses it.
     */
    internal fun <T> read(block: (MarketReadView) -> T): MarketRead<T> = run(gated = true, block)

    private fun <T> run(gated: Boolean, block: (MarketReadView) -> T): MarketRead<T> = synchronized(sql) {
        if (closed) return MarketRead.Failed(MarketReaderFailure.CLOSED)
        try {
            MarketRead.Success(sql.readTransaction {
                format.verifySchema(VerificationOnly(sql))
                val view = MarketReadView(sql, format)
                try {
                    view.verifyDataset(datasetId)
                    if (gated) view.attestation = gate?.admit { text, arguments -> sql.query(text, arguments) }
                    block(view)
                } finally { view.expire() }
            })
        } catch (failure: MarketTrustException) { MarketRead.Failed(MarketReaderFailure.UNTRUSTED, failure.failure) }
        catch (failure: MarketStorageException) { MarketRead.Failed(reasonFor(failure.code)) }
        catch (_: Exception) { MarketRead.Failed(MarketReaderFailure.FAILURE) }
    }

    /** Lets the shared schema verification run over a query-only connection; any execution attempt fails. */
    private class VerificationOnly(private val read: MarketSqlReadConnection) : MarketSqlConnection {
        override fun execute(sql: String, arguments: List<String?>): Unit =
            throw MarketStorageException(MarketStorageError.SQL_FAILURE, "READ_ONLY")
        override fun query(sql: String, arguments: List<String?>) = read.query(sql, arguments)
        override fun <T> transaction(block: () -> T): T = read.readTransaction(block)
        override fun close() = Unit
    }

    override fun close() = synchronized(sql) { if (!closed) { closed = true; sql.close() } }
}

/**
 * The reads available inside one read transaction. Every statement is a bounded SELECT or a read-only PRAGMA. A query
 * that selects by stored values leaves out a row whose damaged values no longer match, so its rows state nothing about
 * completeness.
 */
internal class MarketReadView internal constructor(private val sql: MarketSqlReadConnection,
    private val format: MarketStorageFormat) {
    private var active = true
    private val columnCache = HashMap<String, List<ExactColumns.Column>>()
    internal fun expire() { active = false }

    val schemaFingerprint: String = format.schemaFingerprint
    val databaseVersion: Int = format.userVersion

    /** Not null only when this read passed a trust gate. */
    var attestation: MarketTrustAttestation? = null
        internal set

    private fun query(text: String, arguments: List<String?> = emptyList()): List<Map<String, String?>> {
        demand(active, MarketStorageError.CLOSED, "VIEW_EXPIRED")
        return sql.query(text, arguments)
    }

    private fun bounded(limit: Int): String {
        require(limit in 1..MAX_ROWS_PER_QUERY)
        return limit.toString()
    }

    /** The V1 columns of a table, which the row codec reads. A later format's own columns are judged by its gate. */
    private fun columns(table: String): List<ExactColumns.Column> = columnCache.getOrPut(table) {
        query("SELECT name,type FROM pragma_table_info(?)", listOf(table))
            .map { ExactColumns.Column(it.text("name"), it.text("type") == "INTEGER") }
            .filterNot { it.name in format.extraColumns(table) }
            .also { demand(it.isNotEmpty(), MarketStorageError.INCOMPATIBLE_SCHEMA, "COLUMNS") }
    }

    private fun columns(table: String, names: List<String>) = columns(table).filter { it.name in names }
    private fun list(table: String) = ExactColumns.selectList(columns(table), table)
    private fun list(table: String, names: List<String>) = ExactColumns.selectList(columns(table, names), table)
    private fun exact(table: String, row: Map<String, String?>) = ExactColumns.read(columns(table), row)
    private fun exact(table: String, names: List<String>, row: Map<String, String?>) =
        ExactColumns.read(columns(table, names), row)

    /** The stored text encoding must be UTF-8, the only one whose bytes are decoded here, and the identity exact. */
    internal fun verifyDataset(datasetId: DatasetId) {
        demand(query("SELECT encoding FROM pragma_encoding").singleOrNull()?.values?.singleOrNull() == "UTF-8",
            MarketStorageError.INCOMPATIBLE_SCHEMA, "ENCODING")
        val metadata = query("SELECT ${list("market_metadata")} FROM market_metadata LIMIT 2").singleOrNull()
            ?.let { exact("market_metadata", it) }
        val values = metadata?.values
        demand(metadata != null && metadata.readable && values != null && values["format"] == format.formatName &&
            values["db_version"] == format.userVersion.toString() && values["schema_fingerprint"] == format.schemaFingerprint,
            MarketStorageError.INCOMPATIBLE_SCHEMA, "METADATA")
        demand(values?.get("dataset_id") == datasetId.value, MarketStorageError.WRONG_DATASET)
    }

    fun tableCounts(): MarketTableCounts {
        fun count(table: String) = query("SELECT COUNT(*) AS amount FROM $table").single().number("amount")
        return MarketTableCounts(count("ingest_sessions"), count("session_high_water"), count("raw_receipts"),
            count("canonical_revisions"), count("bar_lineage"), count("bar_quality_flags"))
    }

    fun boundary(): StoredBoundary = StoredBoundary(tableCounts(),
        query("SELECT data_version FROM pragma_data_version").single().number("data_version"))

    /**
     * Rows of each evidence table holding a value whose storage class is not the declared one, counted up to [limit].
     * SQLite accepts such values and its own checks do not report them in text columns.
     */
    fun mistypedRows(limit: Int): Map<String, Int> {
        val cap = bounded(limit)
        return EVIDENCE_TABLES.associateWith { table ->
            val mistyped = columns(table).joinToString(" OR ") {
                val declared = if (it.integer) "integer" else "text"
                "typeof(${it.name}) NOT IN ('$declared','null')"
            }
            query("SELECT COUNT(*) AS amount FROM (SELECT 1 FROM $table WHERE $mistyped LIMIT ?)", listOf(cap))
                .single().number("amount").toInt()
        }
    }

    /** Number of problems SQLite itself reports, each check capped at [limit]. Zero means neither found one. */
    fun structuralProblems(limit: Int): Pair<Int, Int> {
        val cap = bounded(limit)
        val integrity = query("PRAGMA integrity_check($cap)").count { it.values.firstOrNull() != "ok" }
        val foreignKeys = query("SELECT \"table\" AS name FROM pragma_foreign_key_check LIMIT ?", listOf(cap)).size
        return integrity to foreignKeys
    }

    private fun sessionSelect() = "SELECT ingest_sessions.rowid AS anchor,${list("ingest_sessions")}," +
        "session_high_water.session_id IS NOT NULL AS water_present," +
        ExactColumns.selectList(columns("session_high_water"), "session_high_water", WATER) +
        " FROM ingest_sessions LEFT JOIN session_high_water ON session_high_water.session_id=ingest_sessions.session_id"

    /** [after] must come from a row with textIdentity: only an exactly read identifier can position a page. */
    fun sessionPage(after: String?, limit: Int): List<StoredSessionRow> {
        val where = if (after == null) "" else "WHERE ingest_sessions.session_id>? "
        return query("${sessionSelect()} ${where}ORDER BY ingest_sessions.session_id LIMIT ?",
            listOfNotNull(after, bounded(limit))).map(::sessionRow)
    }

    fun session(sessionId: String): StoredSessionRow? =
        query("${sessionSelect()} WHERE ingest_sessions.session_id=? LIMIT 1", listOf(sessionId)).singleOrNull()
            ?.let(::sessionRow)

    /** Every session row in session order, for a complete traversal. */
    internal fun sessionScan(after: Long?, limit: Int): List<Anchored<StoredSessionRow>> {
        val where = if (after == null) "" else
            "WHERE ingest_sessions.session_id>(SELECT session_id FROM ingest_sessions WHERE rowid=?) "
        return query("${sessionSelect()} ${where}ORDER BY ingest_sessions.session_id LIMIT ?",
            listOfNotNull(after?.toString(), bounded(limit))).map { Anchored(it.number("anchor"), sessionRow(it)) }
    }

    private fun sessionRow(row: Map<String, String?>): StoredSessionRow {
        val session = exact("ingest_sessions", row)
        val water = ExactColumns.read(columns("session_high_water"), row, WATER)
        val source = if (SOURCE_NAMES.any { it in session.unreadable }) null
            else decode { MarketRowCodec.source(session.values) }
        return StoredSessionRow(session.values["session_id"].orEmpty(), source, water.values["sequence"]?.toLongOrNull(),
            row["water_present"] == "1", session.values["session_id"] != null, water.readable)
    }

    fun prefix(sessionId: String, through: Long): StoredPrefix {
        val row = query("SELECT COUNT(*) AS amount,MIN(sequence) AS first,MAX(sequence) AS last FROM raw_receipts WHERE session_id=? AND sequence<=?",
            listOf(sessionId, through.toString())).single()
        val mistyped = query("SELECT 1 AS found FROM raw_receipts WHERE session_id=? AND (typeof(sequence)<>'integer' OR (sequence<=? AND ($UNTYPED_TIMES))) LIMIT 1",
            listOf(sessionId, through.toString())).isNotEmpty()
        return StoredPrefix(row.number("amount"), row["first"]?.toLongOrNull(), row["last"]?.toLongOrNull(), mistyped)
    }

    /**
     * One receipt that belongs to no stored session with its source, or null when every receipt has an owner. Reading
     * session by session would pass such a receipt over without saying so.
     */
    fun unownedReceipt(): StoredReceiptRow? = query("SELECT ${list("raw_receipts")} FROM raw_receipts WHERE NOT EXISTS " +
        "(SELECT 1 FROM ingest_sessions WHERE ingest_sessions.session_id=raw_receipts.session_id " +
        "AND ingest_sessions.provider=raw_receipts.provider AND ingest_sessions.feed=raw_receipts.feed " +
        "AND ingest_sessions.source_class=raw_receipts.source_class) LIMIT 1").singleOrNull()?.let(::receiptRow)

    /** Every receipt of one session after a sequence and up to a high-water, whatever its content. */
    fun prefixReceipts(sessionId: String, afterSequence: Long, throughSequence: Long, limit: Int): List<StoredReceiptRow> =
        query("SELECT ${list("raw_receipts")} FROM raw_receipts WHERE session_id=? AND sequence>? AND sequence<=? ORDER BY raw_receipts.sequence LIMIT ?",
            listOf(sessionId, afterSequence.toString(), throughSequence.toString(), bounded(limit))).map(::receiptRow)

    /** Receipts of one session after a sequence, up to a high-water, inside an event range and an availability cutoff. */
    fun sessionReceipts(sessionId: String, afterSequence: Long, throughSequence: Long, range: MarketTimeRange,
        cutoff: MarketTimestamp, limit: Int): List<StoredReceiptRow> =
        query("SELECT ${list("raw_receipts")} FROM raw_receipts WHERE session_id=? AND sequence>? AND sequence<=? AND ${inRange("event")} AND ${atOrBefore("available")} ORDER BY raw_receipts.sequence LIMIT ?",
            listOf(sessionId, afterSequence.toString(), throughSequence.toString()) + rangeArguments(range) +
                timeArguments(cutoff) + bounded(limit)).map(::receiptRow)

    /** Every stored receipt in (session, sequence) order, for a complete traversal. */
    internal fun receiptScan(after: Long?, limit: Int): List<Anchored<StoredReceiptRow>> {
        val where = if (after == null) "" else
            "WHERE (raw_receipts.session_id,raw_receipts.sequence)>(SELECT session_id,sequence FROM raw_receipts WHERE rowid=?) "
        return query("SELECT raw_receipts.rowid AS anchor,${list("raw_receipts")} FROM raw_receipts ${where}ORDER BY raw_receipts.session_id,raw_receipts.sequence LIMIT ?",
            listOfNotNull(after?.toString(), bounded(limit))).map { Anchored(it.number("anchor"), receiptRow(it)) }
    }

    /** True when the same provider native identity is stored with different content. */
    fun providerIdentityConflict(identity: MarketFingerprint, content: MarketFingerprint): Boolean =
        query("SELECT content_fp FROM raw_receipts WHERE event_identity_kind='PROVIDER_ID' AND event_identity_fp=? AND content_fp<>? LIMIT 1",
            listOf(identity.hex, content.hex)).isNotEmpty()

    /**
     * Receipts whose provider native identity is stored with more than one content, in session and sequence order. A
     * repeated receipt of the same content is not one, and a receipt without a provider identity never is.
     */
    fun conflictingProviderReceipts(limit: Int): List<StoredReceiptRow> =
        query("SELECT ${list("raw_receipts")} FROM raw_receipts WHERE raw_receipts.event_identity_kind='PROVIDER_ID' " +
            "AND raw_receipts.event_identity_fp IN (SELECT event_identity_fp FROM raw_receipts " +
            "WHERE event_identity_kind='PROVIDER_ID' GROUP BY event_identity_fp HAVING COUNT(DISTINCT content_fp)>1) " +
            "ORDER BY raw_receipts.session_id,raw_receipts.sequence LIMIT ?", listOf(bounded(limit))).map(::receiptRow)

    /** [after] must be a series with a readable identity. */
    fun seriesPage(after: StoredSeriesKey?, limit: Int): List<StoredSeriesKey> {
        val order = qualified("raw_receipts", SERIES_NAMES)
        val where = if (after == null) "" else "WHERE ($order) > (?,?,?,?,?,?) "
        return query("SELECT ${list("raw_receipts", SERIES_NAMES)} FROM raw_receipts ${where}GROUP BY $order ORDER BY $order LIMIT ?",
            (after?.let(::seriesArguments) ?: emptyList()) + bounded(limit))
            .map { seriesKey(exact("raw_receipts", SERIES_NAMES, it)) }
    }

    /** First or last event instant stored for a series, over every receipt type. null: none, or unreadable. */
    fun seriesBound(series: StoredSeriesKey, last: Boolean): MarketTimestamp? =
        query("SELECT ${list("raw_receipts", EVENT_NAMES)} FROM raw_receipts WHERE $SERIES_EQUALS ORDER BY ${eventOrder(last)} LIMIT 1",
            seriesArguments(series)).singleOrNull()?.let(::eventTime)

    /** First or last bar event instant inside one committed session prefix. */
    fun sessionBarBound(sessionId: String, throughSequence: Long, last: Boolean): MarketTimestamp? =
        query("SELECT ${list("raw_receipts", EVENT_NAMES)} FROM raw_receipts WHERE session_id=? AND sequence<=? AND $BAR_TYPES ORDER BY ${eventOrder(last)} LIMIT 1",
            listOf(sessionId, throughSequence.toString())).singleOrNull()?.let(::eventTime)

    private fun eventOrder(last: Boolean) = if (last) "raw_receipts.event_sec DESC,raw_receipts.event_nano DESC"
        else "raw_receipts.event_sec,raw_receipts.event_nano"

    private fun eventTime(row: Map<String, String?>): MarketTimestamp? {
        val read = exact("raw_receipts", EVENT_NAMES, row)
        return if (read.readable) decode { read.values.timestamp("event") } else null
    }

    /** Distinct bar minutes in identity and event order, optionally restricted to one series within bounds. */
    fun minuteKeys(after: StoredMinuteKey?, limit: Int, series: StoredSeriesKey? = null, range: MarketTimeRange? = null,
        cutoff: MarketTimestamp? = null): List<StoredMinuteKey> {
        val clauses = mutableListOf(BAR_TYPES)
        val arguments = mutableListOf<String>()
        if (series != null) { clauses += SERIES_EQUALS; arguments += seriesArguments(series) }
        if (range != null) { clauses += inRange("event"); arguments += rangeArguments(range) }
        if (cutoff != null) { clauses += atOrBefore("available"); arguments += timeArguments(cutoff) }
        val order = qualified("raw_receipts", MINUTE_NAMES)
        if (after != null) {
            clauses += "($order) > (?,?,?,?,?,?,CAST(? AS INTEGER),CAST(? AS INTEGER))"
            arguments += seriesArguments(after.series) + after.eventSecond.toString() + after.eventNano.toString()
        }
        return query("SELECT ${list("raw_receipts", MINUTE_NAMES)} FROM raw_receipts WHERE ${clauses.joinToString(" AND ")} GROUP BY $order ORDER BY $order LIMIT ?",
            arguments + bounded(limit)).map {
            val read = exact("raw_receipts", MINUTE_NAMES, it)
            StoredMinuteKey(seriesKey(read), read.values.number("event_sec"), read.values.number("event_nano"))
        }
    }

    /** Every distinct bar minute, for a complete traversal. item == null: the stored key cannot be read exactly. */
    internal fun minuteScan(after: Long?, limit: Int): List<Anchored<StoredMinuteKey?>> {
        val order = qualified("raw_receipts", MINUTE_NAMES)
        val cursor = if (after == null) "" else
            " AND ($order)>(SELECT ${MINUTE_NAMES.joinToString(",")} FROM raw_receipts WHERE rowid=?)"
        return query("SELECT MIN(raw_receipts.rowid) AS anchor,${list("raw_receipts", MINUTE_NAMES)} FROM raw_receipts WHERE $BAR_TYPES$cursor GROUP BY $order ORDER BY $order LIMIT ?",
            listOfNotNull(after?.toString(), bounded(limit))).map { row ->
            val read = exact("raw_receipts", MINUTE_NAMES, row)
            val second = read.values["event_sec"]?.toLongOrNull()
            val nano = read.values["event_nano"]?.toLongOrNull()
            Anchored(row.number("anchor"),
                if (!read.readable || second == null || nano == null) null else StoredMinuteKey(seriesKey(read), second, nano))
        }
    }

    /** [after] must come from a receipt that was read exactly. */
    fun minuteReceipts(key: StoredMinuteKey, after: StoredReceiptPosition?, limit: Int): List<StoredReceiptRow> {
        val clauses = if (after == null) "" else " AND (session_id>? OR (session_id=? AND sequence>?))"
        val cursor = if (after == null) emptyList() else listOf(after.sessionId, after.sessionId, after.sequence.toString())
        return query("SELECT ${list("raw_receipts")} FROM raw_receipts WHERE $SERIES_EQUALS AND event_sec=? AND event_nano=? AND $BAR_TYPES$clauses ORDER BY raw_receipts.session_id,raw_receipts.sequence LIMIT ?",
            seriesArguments(key.series) + key.eventSecond.toString() + key.eventNano.toString() + cursor + bounded(limit))
            .map(::receiptRow)
    }

    fun barEvidenceExists(key: StoredMinuteKey): Boolean = minuteReceipts(key, null, 1).isNotEmpty()

    /** Every stored revision chain, for a complete traversal. item == null: the chain identity cannot be read exactly. */
    internal fun revisionScan(after: Long?, limit: Int): List<Anchored<StoredRevisionGroup?>> {
        val order = qualified("canonical_revisions", GROUP_NAMES)
        val where = if (after == null) "" else
            "WHERE ($order)>(SELECT ${GROUP_NAMES.joinToString(",")} FROM canonical_revisions WHERE rowid=?) "
        return query("SELECT MIN(canonical_revisions.rowid) AS anchor,${list("canonical_revisions", GROUP_NAMES)} FROM canonical_revisions ${where}GROUP BY $order ORDER BY $order LIMIT ?",
            listOfNotNull(after?.toString(), bounded(limit))).map { row ->
            val read = exact("canonical_revisions", GROUP_NAMES, row)
            val logical = read.values["logical_id"]
            val schema = read.values["dataset_schema_version"]?.toLongOrNull()
            val canonical = read.values["canonical_version"]?.toLongOrNull()
            Anchored(row.number("anchor"), if (logical == null || schema == null || canonical == null) null
                else StoredRevisionGroup(logical, schema, canonical))
        }
    }

    /** Every stored revision in row order, for a complete verification that depends on no index of the table. */
    internal fun revisionRowScan(after: Long?, limit: Int): List<Anchored<StoredRevisionRow>> {
        val where = if (after == null) "" else "WHERE canonical_revisions.rowid>CAST(? AS INTEGER) "
        return query("SELECT canonical_revisions.rowid AS anchor,${list("canonical_revisions")} FROM canonical_revisions ${where}ORDER BY canonical_revisions.rowid LIMIT ?",
            listOfNotNull(after?.toString(), bounded(limit))).map { Anchored(it.number("anchor"), revisionRow(it)) }
    }

    fun revisionById(revisionId: String): StoredRevisionRow? =
        query("SELECT ${list("canonical_revisions")} FROM canonical_revisions WHERE revision_id=? LIMIT 1", listOf(revisionId))
            .singleOrNull()?.let(::revisionRow)

    /**
     * Identifiers of the revisions citing a receipt of one session prefix, in identifier order. null: an identifier that
     * cannot be read exactly. [after] must have been read exactly.
     */
    fun citingRevisions(sessionId: String, throughSequence: Long, after: String?, limit: Int): List<String?> {
        val cursor = if (after == null) "" else " AND bar_lineage.revision_id>?"
        return query("SELECT ${list("bar_lineage", listOf("revision_id"))} FROM bar_lineage WHERE bar_lineage.session_id=? AND bar_lineage.sequence<=?$cursor GROUP BY bar_lineage.revision_id ORDER BY bar_lineage.revision_id LIMIT ?",
            listOfNotNull(sessionId, throughSequence.toString(), after, bounded(limit)))
            .map { exact("bar_lineage", listOf("revision_id"), it).values["revision_id"] }
    }

    /** Stored revisions of one chain in revision order. */
    fun revisions(group: StoredRevisionGroup, limit: Int): List<StoredRevisionRow> =
        query("SELECT ${list("canonical_revisions")} FROM canonical_revisions WHERE logical_id=? AND dataset_schema_version=? AND canonical_version=? ORDER BY canonical_revisions.revision_number LIMIT ?",
            listOf(group.logicalId, group.schemaVersion.toString(), group.canonicalVersion.toString(), bounded(limit)))
            .map(::revisionRow)

    /** Stored revisions of one series whose start is inside the range and which are available at the cutoff. */
    fun seriesRevisions(series: StoredSeriesKey, range: MarketTimeRange, cutoff: MarketTimestamp,
        schemaVersion: DatasetSchemaVersion, canonicalVersion: CanonicalizationVersion, after: StoredRevisionPosition?,
        limit: Int): List<StoredRevisionRow> {
        val order = qualified("canonical_revisions", REVISION_ORDER_NAMES)
        val cursor = if (after == null) "" else
            " AND ($order) > (CAST(? AS INTEGER),CAST(? AS INTEGER),CAST(? AS INTEGER),CAST(? AS INTEGER),?)"
        val position = if (after == null) emptyList() else listOf(after.startSecond.toString(), after.startNano.toString(),
            after.intervalSeconds.toString(), after.number.toString(), after.revisionId)
        return query("SELECT ${list("canonical_revisions")} FROM canonical_revisions WHERE $SERIES_EQUALS AND dataset_schema_version=? AND canonical_version=? AND ${inRange("start")} AND ${atOrBefore("available")}$cursor ORDER BY $order LIMIT ?",
            seriesArguments(series) + schemaVersion.value.toString() + canonicalVersion.value.toString() +
                rangeArguments(range) + timeArguments(cutoff) + position + bounded(limit)).map(::revisionRow)
    }

    private fun receiptRow(row: Map<String, String?>): StoredReceiptRow {
        val read = exact("raw_receipts", row)
        return StoredReceiptRow(read.values["session_id"].orEmpty(), read.values["sequence"]?.toLongOrNull(),
            read.values["content_fp"]?.takeIf(FINGERPRINT::matches),
            if (read.readable) decode { MarketRowCodec.raw(read.values) } else null)
    }

    private fun revisionRow(row: Map<String, String?>): StoredRevisionRow {
        val read = exact("canonical_revisions", row)
        val values = read.values
        val id = values["revision_id"]
        val stored = if (id == null) emptyList() else
            query("SELECT ${list("bar_lineage")} FROM bar_lineage WHERE revision_id=? ORDER BY bar_lineage.session_id,bar_lineage.sequence LIMIT ?",
                listOf(id, (MAX_LINEAGE + 1).toString())).map { exact("bar_lineage", it) }
        val lineage = stored.take(MAX_LINEAGE).map { reference ->
            val session = reference.values["session_id"]
            val sequence = reference.values["sequence"]
            val receipt = if (session == null || sequence == null) null else
                query("SELECT ${list("raw_receipts")} FROM raw_receipts WHERE session_id=? AND sequence=? LIMIT 1",
                    listOf(session, sequence)).singleOrNull()?.let(::receiptRow)
            StoredLineageRow(session.orEmpty(), sequence?.toLongOrNull(), reference.values["content_fp"],
                reference.values["parser_version"]?.toLongOrNull(), reference.values["dataset_schema_version"]?.toLongOrNull(),
                receipt)
        }
        val flags = if (id == null) emptyList() else
            query("SELECT ${list("bar_quality_flags")} FROM bar_quality_flags WHERE revision_id=? ORDER BY bar_quality_flags.flag LIMIT ?",
                listOf(id, "16")).map { exact("bar_quality_flags", it) }
        val truncated = stored.size > MAX_LINEAGE
        val trusted = read.readable && stored.all { it.readable } && flags.all { it.readable }
        val bar = if (truncated || !trusted) null else decode {
            val references = lineage.map { requireNotNull(it.receipt?.event).reference() }
            MarketRowCodec.bar(values, BarEvidence(references, flags.map { BarQualityFlag.valueOf(it.values.text("flag")) }))
        }
        return StoredRevisionRow(id.orEmpty(), values["logical_id"].orEmpty(), seriesKey(read),
            values["interval_seconds"]?.toLongOrNull(), values["start_sec"]?.toLongOrNull(), values["start_nano"]?.toLongOrNull(),
            values["revision_number"]?.toLongOrNull(), values["dataset_schema_version"]?.toLongOrNull(),
            values["canonical_version"]?.toLongOrNull(), values["content_fp"], values["previous_content_fp"],
            decode { values.timestamp("available") }, decode { values.timestamp("received") },
            VALUE_COLUMNS.map { values[it] }, lineage, truncated, bar, read.readable)
    }

    /** One unreadable column makes the whole series unreadable: a partial identity must not match anything. */
    private fun seriesKey(read: ExactColumns.Row): StoredSeriesKey {
        fun value(name: String) = if (SERIES_NAMES.any { it in read.unreadable }) "" else read.values[name].orEmpty()
        return StoredSeriesKey(value("provider"), value("feed"), value("source_class"), value("asset_class"),
            value("canonical_symbol"), value("provider_symbol"))
    }

    private fun seriesArguments(series: StoredSeriesKey) = listOf(series.provider, series.feed, series.sourceClass,
        series.assetClass, series.canonicalSymbol, series.providerSymbol)

    private fun qualified(table: String, names: List<String>) = names.joinToString(",") { "$table.$it" }

    /** Half open: start inclusive, end exclusive, to the nanosecond. */
    private fun inRange(prefix: String) = "(${prefix}_sec>? OR (${prefix}_sec=? AND ${prefix}_nano>=?)) AND " +
        "(${prefix}_sec<? OR (${prefix}_sec=? AND ${prefix}_nano<?))"
    private fun rangeArguments(range: MarketTimeRange) = timeArguments(range.startInclusive) + timeArguments(range.endExclusive)

    private fun atOrBefore(prefix: String) = "(${prefix}_sec<? OR (${prefix}_sec=? AND ${prefix}_nano<=?))"
    private fun timeArguments(time: MarketTimestamp) =
        listOf(time.epochSecond.toString(), time.epochSecond.toString(), time.nanoAdjustment.toString())

    private fun <T> decode(block: () -> T): T? = try { block() } catch (_: RuntimeException) { null }

    companion object {
        const val MAX_ROWS_PER_QUERY = 1_024
        const val MAX_LINEAGE = 512
        private const val WATER = "water_"
        private val FINGERPRINT = Regex("[0-9a-f]{64}")
        private val SOURCE_NAMES = listOf("provider", "feed", "source_class")
        private val SERIES_NAMES = SOURCE_NAMES + listOf("asset_class", "canonical_symbol", "provider_symbol")
        private val EVENT_NAMES = listOf("event_sec", "event_nano")
        private val MINUTE_NAMES = SERIES_NAMES + EVENT_NAMES
        private val GROUP_NAMES = listOf("logical_id", "dataset_schema_version", "canonical_version")
        private val REVISION_ORDER_NAMES =
            listOf("start_sec", "start_nano", "interval_seconds", "revision_number", "revision_id")
        private const val BAR_TYPES = "event_type IN ('BAR','BAR_UPDATE')"
        private const val SERIES_EQUALS =
            "provider=? AND feed=? AND source_class=? AND asset_class=? AND canonical_symbol=? AND provider_symbol=?"
        private const val UNTYPED_TIMES = "typeof(event_sec)<>'integer' OR typeof(event_nano)<>'integer' OR " +
            "typeof(received_sec)<>'integer' OR typeof(received_nano)<>'integer' OR typeof(available_sec)<>'integer' OR " +
            "typeof(available_nano)<>'integer'"
        private val EVIDENCE_TABLES = listOf("ingest_sessions", "session_high_water", "raw_receipts",
            "canonical_revisions", "bar_lineage", "bar_quality_flags")
        private val VALUE_COLUMNS = listOf("open_value", "high_value", "low_value", "close_value", "volume", "trade_count", "vwap")
    }
}
