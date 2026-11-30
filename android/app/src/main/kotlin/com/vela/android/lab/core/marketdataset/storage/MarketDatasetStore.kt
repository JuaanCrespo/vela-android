package com.vela.android.lab.core.marketdataset.storage

import com.vela.android.lab.core.marketdataset.domain.*

/** Format specific columns of the rows one append inserts. V1 adds none. */
internal class MarketRowExtras(
    val session: (IngestSessionRegistration) -> Map<String, String?> = { emptyMap() },
    val receipt: (RawMarketEventEnvelope) -> Map<String, String?> = { emptyMap() },
    val revision: (CanonicalMarketBar) -> Map<String, String?> = { emptyMap() },
) {
    companion object { val NONE = MarketRowExtras() }
}

/**
 * Explicitly opened, owned connection. No collector, singleton, application or execution wiring.
 *
 * Stored text is read as its exact bytes and every column must have its declared storage class: a row that cannot be read
 * exactly is a data integrity failure, never a converted value.
 */
class MarketDatasetStore private constructor(private val sql: MarketSqlConnection, val datasetId: DatasetId,
    private val format: MarketStorageFormat) : AutoCloseable {
    private var closed = false
    private var inside = false
    private val columnCache = HashMap<String, List<ExactColumns.Column>>()

    companion object {
        internal fun open(sql: MarketSqlConnection, datasetId: DatasetId): MarketDatasetStore =
            open(sql, datasetId, MarketStorageFormat.V1, emptyMap(), create = true)

        /**
         * create: an empty database may be given this format, with [metadata] as the extra metadata columns. Otherwise
         * only an existing database of exactly this format opens. The connection is closed when opening fails.
         */
        internal fun open(sql: MarketSqlConnection, datasetId: DatasetId, format: MarketStorageFormat,
            metadata: Map<String, String>, create: Boolean): MarketDatasetStore {
            val store = MarketDatasetStore(sql, datasetId, format)
            try {
                store.access {
                    val version = sql.query("PRAGMA user_version").single().values.single()?.toLongOrNull()
                    if (version == 0L && create) {
                        demand(sql.query("SELECT name FROM sqlite_master WHERE name NOT GLOB 'sqlite_*'").isEmpty(), MarketStorageError.INCOMPATIBLE_SCHEMA)
                        format.statements.forEach { sql.execute(it) }
                        sql.insert("market_metadata", linkedMapOf<String, String?>("singleton" to "1", "format" to format.formatName,
                            "db_version" to format.userVersion.toString(), "dataset_id" to datasetId.value,
                            "schema_fingerprint" to format.schemaFingerprint).apply { putAll(metadata) })
                        sql.execute("PRAGMA user_version=${format.userVersion}")
                    }
                    store.verifySchema()
                }
                return store
            } catch (failure: Throwable) {
                try { sql.close() } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
                throw failure
            }
        }

        private val EVIDENCE_TABLES = listOf("market_metadata", "ingest_sessions", "session_high_water", "raw_receipts",
            "canonical_revisions", "bar_lineage", "bar_quality_flags")
    }

    private fun verifySchema() {
        format.verifySchema(sql)
        demand(sql.query("SELECT encoding FROM pragma_encoding").singleOrNull()?.values?.singleOrNull() == "UTF-8",
            MarketStorageError.INCOMPATIBLE_SCHEMA, "ENCODING")
        val metadata = exactRows("market_metadata", "LIMIT 2").singleOrNull()
        demand(metadata != null && metadata.readable, MarketStorageError.INCOMPATIBLE_SCHEMA, "METADATA")
        val actual = metadata!!.values
        demand(actual["format"] == format.formatName && actual["db_version"] == format.userVersion.toString() &&
            actual["schema_fingerprint"] == format.schemaFingerprint, MarketStorageError.INCOMPATIBLE_SCHEMA, "METADATA")
        demand(actual["dataset_id"] == datasetId.value, MarketStorageError.WRONG_DATASET)
    }

    /** The V1 columns of a table: what the published row codec reads. Format specific columns are left out. */
    private fun columns(table: String): List<ExactColumns.Column> = columnCache.getOrPut(table) {
        sql.query("SELECT name,type FROM pragma_table_info(?)", listOf(table))
            .map { ExactColumns.Column(it.text("name"), it.text("type") == "INTEGER") }
            .filterNot { it.name in format.extraColumns(table) }
            .also { demand(it.isNotEmpty(), MarketStorageError.INCOMPATIBLE_SCHEMA, "COLUMNS") }
    }

    /** [clause] follows the table name. Result names repeat stored names, so it must qualify them when ordering. */
    private fun exactRows(table: String, clause: String, arguments: List<String?> = emptyList()): List<ExactColumns.Row> {
        val selected = columns(table)
        return sql.query("SELECT ${ExactColumns.selectList(selected, table)} FROM $table $clause", arguments)
            .map { ExactColumns.read(selected, it) }
    }

    private fun strict(table: String, clause: String, arguments: List<String?>): List<Map<String, String?>> =
        exactRows(table, clause, arguments).map {
            demand(it.readable, MarketStorageError.DATA_INTEGRITY_ERROR, "UNREADABLE_$table")
            it.values
        }

    /**
     * Whether any row matches. A strict read compiles a long statement, so a lookup that usually finds nothing asks this
     * first, with the same condition, and reads exactly only what is there.
     */
    private fun anyRow(table: String, condition: String, arguments: List<String?>): Boolean =
        sql.query("SELECT 1 AS found FROM $table WHERE $condition LIMIT 1", arguments).isNotEmpty()

    /** A stored identity of another storage class with the same bytes is damage, never the identity and never absent. */
    private fun demandTextIdentity(table: String, column: String, value: String) = demand(
        sql.query("SELECT 1 AS found FROM $table WHERE $column=CAST(? AS BLOB) LIMIT 1", listOf(value)).isEmpty(),
        MarketStorageError.DATA_INTEGRITY_ERROR, "IDENTITY_STORAGE_CLASS")

    private fun <T> access(block: () -> T): T = synchronized(sql) {
        demand(!closed, MarketStorageError.CLOSED)
        // Set once every statement has run: a failure after that point cannot prove the transaction was not committed.
        var ran = false
        inside = true
        try { sql.transaction { block().also { ran = true } } }
        catch (failure: MarketStorageException) {
            throw if (ran) MarketStorageException(failure.code, failure.diagnostic, commitUncertain = true) else failure
        }
        catch (_: IllegalArgumentException) { throw MarketStorageException(MarketStorageError.DATA_INTEGRITY_ERROR, "DOMAIN_REHYDRATION", ran) }
        catch (_: Exception) { throw MarketStorageException(MarketStorageError.SQL_FAILURE, commitUncertain = ran) }
        finally { inside = false }
    }

    /**
     * One serialized write transaction over a verified schema, for a caller that composes several statements. Everything
     * or nothing is committed. Only the functions marked "inside a transaction" may be called from the block.
     */
    internal fun <T> inTransaction(block: () -> T): T = access { verifySchema(); block() }

    /** Inside a transaction. */
    internal fun query(statement: String, arguments: List<String?> = emptyList()): List<Map<String, String?>> {
        check(inside)
        return sql.query(statement, arguments)
    }

    /** Inside a transaction. Only the append-only triggers and constraints of the schema judge the row. */
    internal fun insertRow(table: String, fields: Map<String, String?>) {
        check(inside)
        sql.insert(table, fields)
    }

    /** Inside a transaction. Rows of one table read exactly; [clause] follows the table name. */
    internal fun strictRows(table: String, clause: String,
        arguments: List<String?> = emptyList()): List<Map<String, String?>> {
        check(inside)
        return strict(table, clause, arguments)
    }

    /** Inside a transaction. Every committed bar receipt of one logical minute, up to [limit]. */
    internal fun minuteReceipts(key: LogicalBarIdentity, limit: Int): List<RawMarketEventEnvelope> {
        check(inside)
        val condition = "provider=? AND feed=? AND source_class=? AND asset_class=? AND canonical_symbol=? " +
            "AND provider_symbol=? AND event_sec=? AND event_nano=? AND event_type IN ('BAR','BAR_UPDATE')"
        val minute = listOf(key.source.provider.code, key.source.feed.code, key.source.sourceClass.name,
            key.instrument.assetClass.name, key.instrument.canonicalSymbol.value, key.instrument.providerSymbol.value,
            key.startTime.epochSecond.toString(), key.startTime.nanoAdjustment.toString())
        if (!anyRow("raw_receipts", condition, minute)) return emptyList()
        return strict("raw_receipts", "WHERE $condition ORDER BY raw_receipts.session_id,raw_receipts.sequence LIMIT ?",
            minute + limit.toString()).map(MarketRowCodec::raw)
    }

    /** Inside a transaction. The stored revision chain of one logical minute, in revision order, up to [limit]. */
    internal fun minuteRevisions(key: LogicalBarIdentity, schemaVersion: DatasetSchemaVersion,
        canonicalizationVersion: CanonicalizationVersion, limit: Int): List<CanonicalMarketBar> {
        check(inside)
        val condition = "logical_id=? AND dataset_schema_version=? AND canonical_version=?"
        val chain = listOf(key.fingerprint.hex, schemaVersion.value.toString(), canonicalizationVersion.value.toString())
        if (!anyRow("canonical_revisions", condition, chain)) return emptyList()
        return strict("canonical_revisions", "WHERE $condition ORDER BY canonical_revisions.revision_number LIMIT ?",
            chain + limit.toString()).map(::decodeBar)
    }

    /** Inside a transaction. The latest availability of any committed receipt. */
    internal fun latestAvailability(): MarketTimestamp? = strictRows("raw_receipts",
        "ORDER BY raw_receipts.available_sec DESC,raw_receipts.available_nano DESC LIMIT 1")
        .singleOrNull()?.timestamp("available")

    /** Inside a transaction. True when this provider native identity is stored with another content. */
    internal fun providerContentConflict(identity: MarketFingerprint, content: MarketFingerprint): Boolean =
        query("SELECT content_fp FROM raw_receipts WHERE event_identity_kind='PROVIDER_ID' AND event_identity_fp=? " +
            "AND content_fp<>? LIMIT 1", listOf(identity.hex, content.hex)).isNotEmpty()

    /**
     * Low-level storage append: structure, identity, sequence, predecessor chain and lineage only. It does not derive
     * canonical values, check history or judge the evidence.
     */
    // Keep the published one-argument entry point and its low-level storage semantics intact.
    fun append(batch: MarketAppendBatch): MarketAppendResult = append(batch, null)

    /**
     * The same low-level append which, with a replay context, also refuses evidence later than its cutoff and
     * incomplete coverage of what is stored. It still does not verify that the supplied revisions are derived from
     * valid evidence: that is OfflineDatasetBatchIngestor, the only validated write path. Contradictory evidence
     * given to this method directly can be stored, and only a semantic replay detects it.
     */
    fun append(batch: MarketAppendBatch, replay: MarketReplayContext?): MarketAppendResult =
        access { verifySchema(); appendWithin(batch, replay, MarketRowExtras.NONE) }

    /** Inside a transaction. The body of [append]. */
    internal fun appendWithin(batch: MarketAppendBatch, replay: MarketReplayContext?,
        extras: MarketRowExtras): MarketAppendResult {
        check(inside)
        val sessions = batch.sessions.toList(); val receipts = batch.receipts.toList(); val revisions = batch.revisions.toList()
        // A replay append stores nothing its own cutoff cannot see. The one-argument entry point is unchanged.
        replay?.let { context ->
            demand(receipts.all { it.availableAt <= context.cutoff } && revisions.all { it.availableAt <= context.cutoff },
                MarketStorageError.EVIDENCE_AFTER_CUTOFF)
        }
        replay?.priorEvidence?.forEach { demand(raw(it.ingestPosition) == it, MarketStorageError.HISTORY_NOT_PERSISTED) }
        val newBarKeys = if (replay == null) emptySet() else receipts.filter { raw(it.ingestPosition) == null }
            .mapNotNull(::minuteIdentity).toSet()
        sessions.forEach { register(it, extras) }
        val requiredSessions = (sessions.map { it.session } + receipts.map { it.ingestPosition.session }).toSet()
        val affectedSessions = requiredSessions + revisions.flatMap { it.evidence.references.map { reference -> reference.ingestPosition.session } }
        // Validate existing causal prefixes once per affected session, before retry/new-write handling.
        affectedSessions.forEach { checkedHighWater(it, it in requiredSessions) }
        var insertedRaw = 0; var retryRaw = 0; var insertedBars = 0; var retryBars = 0
        receipts.forEach { if (appendReceipt(it, extras)) insertedRaw++ else retryRaw++ }
        revisions.forEach { if (appendRevision(it, extras)) insertedBars++ else retryBars++ }
        // Checked before COMMIT, in the same reserved writer transaction. Failure rolls back ALL counters/writes.
        replay?.let { verifyReplay(it, receipts, revisions, newBarKeys) }
        return MarketAppendResult(insertedRaw, retryRaw, insertedBars, retryBars)
    }

    private fun minuteIdentity(event: RawMarketEventEnvelope): LogicalBarIdentity? =
        if (event.payload is RawMarketPayload.Bar && BarInterval.ONE_MINUTE.isBoundary(event.eventTime))
            LogicalBarIdentity(event.instrument, event.source, BarInterval.ONE_MINUTE, event.eventTime) else null

    /** Read-only coverage queries: caller existence is not proof of complete cross-session history. */
    private fun verifyReplay(replay: MarketReplayContext, receipts: List<RawMarketEventEnvelope>,
        revisions: List<CanonicalMarketBar>, newBarKeys: Set<LogicalBarIdentity>) {
        val evidence = replay.priorEvidence + receipts
        demand(evidence.size <= 512 && revisions.size <= 512, MarketStorageError.HISTORY_INCOMPLETE)
        val byPosition = evidence.associateBy { it.ingestPosition }
        val byRevision = revisions.associateBy { it.revisionIdentity }
        val cutoff = listOf(replay.cutoff.epochSecond.toString(), replay.cutoff.epochSecond.toString(), replay.cutoff.nanoAdjustment.toString())
        val visible = "(available_sec<? OR (available_sec=? AND available_nano<=?))"
        for (key in evidence.mapNotNull(::minuteIdentity).distinct().sortedBy { it.canonicalText() }) {
            val rawArguments = listOf(key.source.provider.code, key.source.feed.code, key.source.sourceClass.name,
                key.instrument.assetClass.name, key.instrument.canonicalSymbol.value, key.instrument.providerSymbol.value,
                key.startTime.epochSecond.toString(), key.startTime.nanoAdjustment.toString())
            // Include every relevant raw bar, even duplicates and previously deferred corrections without a revision.
            val storedRaw = strict("raw_receipts", "WHERE provider=? AND feed=? AND source_class=? AND asset_class=? AND canonical_symbol=? AND provider_symbol=? AND event_sec=? AND event_nano=? AND event_type IN ('BAR','BAR_UPDATE') AND $visible ORDER BY raw_receipts.session_id,raw_receipts.sequence LIMIT ?",
                rawArguments + cutoff + (byPosition.size + 1).toString())
            demand(storedRaw.all { row -> val event = MarketRowCodec.raw(row); byPosition[event.ingestPosition] == event },
                MarketStorageError.HISTORY_INCOMPLETE)
            val versions = listOf(key.fingerprint.hex, replay.schemaVersion.value.toString(), replay.canonicalizationVersion.value.toString())
            val storedBars = strict("canonical_revisions", "WHERE logical_id=? AND dataset_schema_version=? AND canonical_version=? AND $visible ORDER BY canonical_revisions.revision_number LIMIT ?",
                versions + cutoff + (byRevision.size + 1).toString())
            storedBars.forEachIndexed { index, row ->
                val bar = decodeBar(row)
                parent(bar)
                demand(bar.revision.number == index.toLong() && byRevision[bar.revisionIdentity] == bar, MarketStorageError.HISTORY_INCOMPLETE)
            }
            // Historical identical retries may read their prefix, but new evidence cannot be placed behind anything
            // already stored for the minute: a committed head, or a later receipt that produced no revision. This
            // cutoff would not validate the new receipt together with it.
            if (key in newBarKeys) {
                val after = "(available_sec>? OR (available_sec=? AND available_nano>?))"
                demand(sql.query("SELECT revision_id FROM canonical_revisions WHERE logical_id=? AND dataset_schema_version=? AND canonical_version=? AND $after LIMIT 1",
                    versions + cutoff).isEmpty(), MarketStorageError.HISTORY_INCOMPLETE)
                demand(sql.query("SELECT session_id FROM raw_receipts WHERE provider=? AND feed=? AND source_class=? AND asset_class=? AND canonical_symbol=? AND provider_symbol=? AND event_sec=? AND event_nano=? AND event_type IN ('BAR','BAR_UPDATE') AND $after LIMIT 1",
                    rawArguments + cutoff).isEmpty(), MarketStorageError.HISTORY_INCOMPLETE)
            }
        }
    }
    private fun register(registration: IngestSessionRegistration, extras: MarketRowExtras) {
        demandTextIdentity("ingest_sessions", "session_id", registration.session.value)
        val existing = strict("ingest_sessions", "WHERE session_id=?", listOf(registration.session.value)).singleOrNull()
        if (existing != null) {
            demand(registered(existing) == registration, MarketStorageError.SESSION_CONFLICT)
            return
        }
        sql.insert("ingest_sessions", linkedMapOf<String, String?>("session_id" to registration.session.value, "provider" to registration.source.provider.code,
            "feed" to registration.source.feed.code, "source_class" to registration.source.sourceClass.name).apply { putAll(extras.session(registration)) })
        sql.insert("session_high_water", linkedMapOf("session_id" to registration.session.value, "sequence" to null))
    }
    private fun registered(row: Map<String, String?>) =
        IngestSessionRegistration(IngestSessionId(row.text("session_id")), MarketRowCodec.source(row))
    private fun raw(position: IngestPosition): RawMarketEventEnvelope? {
        val condition = "session_id=? AND sequence=?"
        val arguments = listOf(position.session.value, position.sequence.value.toString())
        if (!anyRow("raw_receipts", condition, arguments)) return null
        return strict("raw_receipts", "WHERE $condition", arguments).singleOrNull()?.let(MarketRowCodec::raw)
    }
    fun readReceipt(position: IngestPosition): RawMarketEventEnvelope? = access {
        verifySchema()
        demandTextIdentity("raw_receipts", "session_id", position.session.value)
        raw(position)
    }
    fun readHighWater(session: IngestSessionId): IngestSequence? = access {
        verifySchema()
        checkedHighWater(session)
    }
    /** Inside a transaction: the high water of a session whose stored prefix is exactly what it claims. */
    internal fun highWaterWithin(session: IngestSessionId): IngestSequence? {
        check(inside)
        return checkedHighWater(session)
    }
    private fun checkedHighWater(session: IngestSessionId, required: Boolean = false): IngestSequence? {
        for (table in listOf("ingest_sessions", "session_high_water", "raw_receipts")) {
            demandTextIdentity(table, "session_id", session.value)
        }
        val ledger = strict("ingest_sessions", "WHERE session_id=?", listOf(session.value)).singleOrNull()
        if (required) demand(ledger != null, MarketStorageError.SESSION_CONFLICT)
        if (ledger != null) registered(ledger)
        val record = strict("session_high_water", "WHERE session_id=?", listOf(session.value)).singleOrNull()
        val water = record?.get("sequence")?.let { IngestSequence(record.number("sequence")) }
        val counts = sql.query("SELECT COUNT(*) AS amount,MIN(sequence) AS first,MAX(sequence) AS last FROM raw_receipts WHERE session_id=?", listOf(session.value)).single()
        val count = counts.number("amount")
        val consistent = when {
            ledger == null -> record == null && count == 0L
            record == null -> false
            count == 0L -> water == null
            else -> water != null && counts["first"] == "0" && counts["last"] == water.value.toString() && water.value == count - 1
        }
        demand(consistent, MarketStorageError.DATA_INTEGRITY_ERROR, "HIGH_WATER")
        return water
    }
    private fun highWater(session: IngestSessionId): IngestSequence? {
        val row = strict("session_high_water", "WHERE session_id=?", listOf(session.value)).singleOrNull() ?: return null
        return row["sequence"]?.let { IngestSequence(row.number("sequence")) }
    }
    private fun appendReceipt(event: RawMarketEventEnvelope, extras: MarketRowExtras): Boolean {
        val existing = raw(event.ingestPosition)
        if (existing != null) {
            demand(existing == event, MarketStorageError.RECEIPT_CONFLICT)
            return false
        }
        val session = strict("ingest_sessions", "WHERE session_id=?", listOf(event.ingestPosition.session.value)).singleOrNull()
        demand(session != null && registered(session) == IngestSessionRegistration(event.ingestPosition.session, event.source), MarketStorageError.SESSION_CONFLICT)
        val previous = highWater(event.ingestPosition.session)?.value
        demand(if (previous == null) event.ingestPosition.sequence.value == 0L else previous < Long.MAX_VALUE && event.ingestPosition.sequence.value == previous + 1,
            MarketStorageError.SEQUENCE_GAP)
        if (event.providerEventId != null) {
            val contradictory = sql.query("SELECT content_fp FROM raw_receipts WHERE event_identity_kind='PROVIDER_ID' AND event_identity_fp=? AND content_fp<>? LIMIT 1",
                listOf(event.eventIdentity.fingerprint.hex, event.contentFingerprint.hex))
            demand(contradictory.isEmpty(), MarketStorageError.PROVIDER_ID_CONFLICT)
        }
        // SQL trigger advances high-water in this same transaction.
        sql.insert("raw_receipts", LinkedHashMap(MarketRowCodec.raw(event)).apply { putAll(extras.receipt(event)) })
        return true
    }
    private fun decodeBar(row: Map<String, String?>): CanonicalMarketBar {
        val id = row.text("revision_id")
        val references = strict("bar_lineage", "WHERE revision_id=? ORDER BY bar_lineage.session_id,bar_lineage.sequence", listOf(id)).map { reference ->
            val position = IngestPosition(IngestSessionId(reference.text("session_id")), IngestSequence(reference.number("sequence")))
            val evidence = raw(position)?.reference() ?: throw MarketStorageException(MarketStorageError.DATA_INTEGRITY_ERROR, "ORPHAN_LINEAGE")
            demand(reference == MarketRowCodec.lineage(id, evidence), MarketStorageError.DATA_INTEGRITY_ERROR, "LINEAGE_CONTENT")
            evidence
        }
        val flags = strict("bar_quality_flags", "WHERE revision_id=? ORDER BY bar_quality_flags.flag", listOf(id)).map { BarQualityFlag.valueOf(it.text("flag")) }
        return MarketRowCodec.bar(row, BarEvidence(references, flags))
    }
    private fun parent(bar: CanonicalMarketBar) {
        if (bar.revision.number == 0L) return
        val row = strict("canonical_revisions", "WHERE logical_id=? AND dataset_schema_version=? AND canonical_version=? AND revision_number=?",
            listOf(bar.identity.fingerprint.hex, bar.schemaVersion.value.toString(), bar.canonicalizationVersion.value.toString(), (bar.revision.number - 1).toString())).singleOrNull()
        demand(row != null, MarketStorageError.REVISION_PARENT, "MISSING_PREDECESSOR")
        val preceding = decodeBar(row!!)
        demand(preceding.contentFingerprint == bar.revision.previousRevisionFingerprint, MarketStorageError.REVISION_PARENT, "PREDECESSOR_CONTENT_FINGERPRINT")
        demand(preceding.availableAt <= bar.availableAt && preceding.receivedAt <= bar.receivedAt, MarketStorageError.REVISION_PARENT, "RETROACTIVE_AVAILABILITY")
    }
    fun readRevision(identity: MarketFingerprint): CanonicalMarketBar? = access {
        verifySchema()
        demandTextIdentity("canonical_revisions", "revision_id", identity.hex)
        strict("canonical_revisions", "WHERE revision_id=?", listOf(identity.hex)).singleOrNull()?.let { decodeBar(it).also(::parent) }
    }
    private fun appendRevision(bar: CanonicalMarketBar, extras: MarketRowExtras): Boolean {
        demandTextIdentity("canonical_revisions", "revision_id", bar.revisionIdentity.hex)
        val identity = listOf(bar.revisionIdentity.hex)
        val existing = if (!anyRow("canonical_revisions", "revision_id=?", identity)) null
            else strict("canonical_revisions", "WHERE revision_id=?", identity).singleOrNull()
        if (existing != null) {
            demand(decodeBar(existing) == bar, MarketStorageError.REVISION_CONFLICT)
            parent(bar)
            return false
        }
        parent(bar)
        for (reference in bar.evidence.references) {
            demand(raw(reference.ingestPosition)?.reference() == reference, MarketStorageError.LINEAGE_CONFLICT)
        }
        sql.insert("canonical_revisions", LinkedHashMap(MarketRowCodec.bar(bar)).apply { putAll(extras.revision(bar)) })
        bar.evidence.references.forEach { sql.insert("bar_lineage", MarketRowCodec.lineage(bar.revisionIdentity.hex, it)) }
        bar.evidence.qualityFlags.forEach { sql.insert("bar_quality_flags", linkedMapOf("revision_id" to bar.revisionIdentity.hex, "flag" to it.name)) }
        return true
    }
    /** Consistent transaction; SQL diagnostics/SELECTs only, with no automatic repair or metadata writes. */
    fun verifyIntegrity(): MarketIntegrityReport = try {
        access {
            val issues = mutableListOf<MarketIntegrityIssue>()
            fun issue(reason: String) { issues += MarketIntegrityIssue(reason) }
            try { verifySchema() } catch (failure: MarketStorageException) { issue("${failure.code}:${failure.diagnostic}") }
            if (sql.query("PRAGMA integrity_check").any { it.values.firstOrNull() != "ok" }) issue("SQLITE_INTEGRITY")
            if (sql.query("PRAGMA foreign_key_check").isNotEmpty()) issue("FOREIGN_KEY")
            // SQLite accepts values of another storage class in text columns and does not report them itself.
            for (table in EVIDENCE_TABLES) {
                val mistyped = columns(table).joinToString(" OR ") {
                    "typeof(${it.name}) NOT IN ('${if (it.integer) "integer" else "text"}','null')"
                }
                if (sql.query("SELECT 1 AS found FROM $table WHERE $mistyped LIMIT 1").isNotEmpty()) issue("STORAGE_CLASS")
            }
            val owners = HashMap<String, MarketSourceIdentity>()
            for (row in exactRows("ingest_sessions", "ORDER BY ingest_sessions.session_id")) {
                val id = row.values["session_id"]
                if (!row.readable || id == null) { issue("SESSION_IDENTITY"); continue }
                try { owners[id] = registered(row.values).source } catch (_: Exception) { issue("SESSION_IDENTITY") }
                val water = exactRows("session_high_water", "WHERE session_id=?", listOf(id)).singleOrNull()
                val counts = sql.query("SELECT COUNT(*) AS amount,MIN(sequence) AS first,MAX(sequence) AS last FROM raw_receipts WHERE session_id=?", listOf(id)).single()
                val count = counts.number("amount")
                if (water == null || !water.readable || if (count == 0L) water.values["sequence"] != null else
                        water.values["sequence"] != counts["last"] || counts["first"] != "0" || water.values["sequence"]?.toLongOrNull() != count - 1) issue("HIGH_WATER")
            }
            for (row in exactRows("raw_receipts", "ORDER BY raw_receipts.session_id,raw_receipts.sequence")) {
                val event = if (!row.readable) null else try { MarketRowCodec.raw(row.values) } catch (_: Exception) { null }
                if (event == null) issue("RAW_CONTENT_OR_IDENTITY")
                else if (owners[event.ingestPosition.session.value] != event.source) issue("SOURCE_OWNERSHIP")
            }
            if (sql.query("SELECT event_identity_fp FROM raw_receipts WHERE event_identity_kind='PROVIDER_ID' GROUP BY event_identity_fp HAVING COUNT(DISTINCT content_fp)>1").isNotEmpty()) issue("PROVIDER_ID_CONFLICT")
            for (row in exactRows("canonical_revisions", "ORDER BY canonical_revisions.logical_id,canonical_revisions.dataset_schema_version,canonical_revisions.canonical_version,canonical_revisions.revision_number")) {
                if (!row.readable) { issue("BAR_DOMAIN_REHYDRATION"); continue }
                try { parent(decodeBar(row.values)) } catch (failure: MarketStorageException) { issue("${failure.code}:${failure.diagnostic}") }
                catch (_: Exception) { issue("BAR_DOMAIN_REHYDRATION") }
            }
            MarketIntegrityReport(issues)
        }
    } catch (failure: MarketStorageException) { MarketIntegrityReport(listOf(MarketIntegrityIssue("${failure.code}:${failure.diagnostic}"))) }

    override fun close() = synchronized(sql) { if (!closed) { closed = true; sql.close() } }
}
