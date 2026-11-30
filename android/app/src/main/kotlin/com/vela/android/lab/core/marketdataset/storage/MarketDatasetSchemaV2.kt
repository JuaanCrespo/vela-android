package com.vela.android.lab.core.marketdataset.storage

import java.security.MessageDigest

/**
 * Market Dataset V2: a separate physical format for new databases only. The evidence columns are those of V1, taken from
 * the V1 statements, so the evidence record semantics and its versions do not change. V2 adds the commit ledger, the
 * generation of every appended row, the full-envelope digest of every receipt and revision and durable session events.
 *
 * Nothing stored here authenticates itself: the digests and the ledger are checked against a reference held outside the
 * database. No V1 database is opened, altered or migrated as this format.
 */
internal object MarketDatasetSchemaV2 {
    const val DATABASE_NAME = "vela_market_dataset_v2.db"
    const val VERSION = 2
    const val FORMAT = "VELA_MARKET_DATASET_V2"

    /** Columns V2 adds to the V1 evidence tables. They are not part of the published row codec. */
    val extraColumns: Map<String, Set<String>> = mapOf(
        "ingest_sessions" to setOf("generation"),
        "raw_receipts" to setOf("generation", "envelope_fp"),
        "canonical_revisions" to setOf("generation", "envelope_fp"),
    )

    private fun integer(name: String, minimum: Long, maximum: Long? = null) =
        "$name INTEGER NOT NULL CHECK (typeof($name) = 'integer' AND $name >= $minimum" +
            (maximum?.let { " AND $name <= $it" } ?: "") + ")"

    private val generation = integer("generation", 1)

    /** The V1 table with columns inserted before its first table constraint. */
    private fun extend(table: String, constraint: String, columns: String): String {
        val statement = MarketDatasetSchema.tables.getValue(table)
        val at = statement.indexOf(constraint)
        check(at > 0 && statement.indexOf(constraint, at + 1) < 0) { "V1 statement changed: $table" }
        return statement.substring(0, at) + ", " + columns + statement.substring(at)
    }

    val tables: Map<String, String> = linkedMapOf(
        "market_metadata" to "CREATE TABLE market_metadata (singleton INTEGER PRIMARY KEY CHECK(singleton=1), format TEXT NOT NULL, db_version INTEGER NOT NULL, dataset_id TEXT NOT NULL, schema_fingerprint TEXT NOT NULL, origin TEXT NOT NULL)",
        "ingest_sessions" to extend("ingest_sessions", ", UNIQUE(session_id", generation),
        "session_high_water" to MarketDatasetSchema.tables.getValue("session_high_water"),
        "raw_receipts" to extend("raw_receipts", ", PRIMARY KEY(session_id,sequence)", "$generation, envelope_fp TEXT NOT NULL"),
        "canonical_revisions" to extend("canonical_revisions", ", UNIQUE(logical_id", "$generation, envelope_fp TEXT NOT NULL"),
        "bar_lineage" to MarketDatasetSchema.tables.getValue("bar_lineage"),
        "bar_quality_flags" to MarketDatasetSchema.tables.getValue("bar_quality_flags"),
        "session_events" to "CREATE TABLE session_events (session_id TEXT NOT NULL REFERENCES ingest_sessions(session_id), ${integer("event_number", 0)}, kind TEXT NOT NULL, ${integer("claimed_sec", -31557014167219200L, 31556889864403199L)}, ${integer("claimed_nano", 0, 999999999)}, detail TEXT NOT NULL, $generation, envelope_fp TEXT NOT NULL, PRIMARY KEY(session_id,event_number))",
        "commit_ledger" to "CREATE TABLE commit_ledger (generation INTEGER PRIMARY KEY CHECK (typeof(generation) = 'integer' AND generation >= 1), operation_id TEXT NOT NULL UNIQUE, operation_kind TEXT NOT NULL, previous_head TEXT NOT NULL, content_digest TEXT NOT NULL, ${integer("session_rows", 0)}, ${integer("receipt_rows", 0)}, ${integer("revision_rows", 0)}, ${integer("event_rows", 0)}, head TEXT NOT NULL UNIQUE)",
    )

    val indexes: Map<String, String> = LinkedHashMap(MarketDatasetSchema.indexes).apply {
        put("session_generation", "CREATE INDEX session_generation ON ingest_sessions(generation,session_id)")
        put("raw_generation", "CREATE INDEX raw_generation ON raw_receipts(generation,session_id,sequence)")
        put("bar_generation", "CREATE INDEX bar_generation ON canonical_revisions(generation,revision_id)")
        put("event_generation", "CREATE INDEX event_generation ON session_events(generation,session_id,event_number)")
    }

    val triggers: Map<String, String> = buildMap {
        for (table in tables.keys) {
            for (operation in listOf("UPDATE", "DELETE")) {
                if (table == "session_high_water" && operation == "UPDATE") continue
                val name = "${table}_${operation.lowercase(java.util.Locale.ROOT)}_blocked"
                put(name, "CREATE TRIGGER $name BEFORE $operation ON $table BEGIN SELECT RAISE(ABORT,'APPEND_ONLY'); END")
            }
        }
        for (name in listOf("high_water_guard", "raw_sequence_guard", "raw_high_water")) {
            put(name, MarketDatasetSchema.triggers.getValue(name))
        }
        put("ledger_sequence_guard", "CREATE TRIGGER ledger_sequence_guard BEFORE INSERT ON commit_ledger BEGIN SELECT CASE WHEN NEW.generation != (SELECT COALESCE(MAX(generation),0)+1 FROM commit_ledger) THEN RAISE(ABORT,'LEDGER_GAP') END; END")
    }

    val statements: List<String> get() = tables.values + indexes.values + triggers.values

    val fingerprint: String = MessageDigest.getInstance("SHA-256").digest(statements.joinToString("\n").toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun normalized(sql: String) = sql.trim().trimEnd(';').replace(Regex("\\s+"), " ")

    fun verify(connection: MarketSqlConnection) {
        val version = connection.query("PRAGMA user_version").single().values.single()?.toLongOrNull()
        demand(version == VERSION.toLong(), MarketStorageError.UNSUPPORTED_SCHEMA)
        val expected = tables.map { (n, s) -> n to ("table" to normalized(s)) }.toMap() +
            indexes.map { (n, s) -> n to ("index" to normalized(s)) }.toMap() +
            triggers.map { (n, s) -> n to ("trigger" to normalized(s)) }.toMap()
        val actual = connection.query("SELECT name,type,sql FROM sqlite_master WHERE name NOT GLOB 'sqlite_*'")
            .associate { it.text("name") to (it.text("type") to normalized(it.text("sql"))) }
        demand(actual == expected, MarketStorageError.INCOMPATIBLE_SCHEMA)
        demand(connection.query("PRAGMA foreign_keys").single().values.single() == "1", MarketStorageError.INCOMPATIBLE_SCHEMA, "FOREIGN_KEYS_DISABLED")
        demand(connection.query("PRAGMA recursive_triggers").single().values.single() == "1", MarketStorageError.INCOMPATIBLE_SCHEMA, "RECURSIVE_TRIGGERS_DISABLED")
    }
}

/** One physical dataset format: how it is created and recognized, and which columns it adds to the evidence tables. */
internal class MarketStorageFormat private constructor(
    val userVersion: Int,
    val formatName: String,
    val schemaFingerprint: String,
    val statements: List<String>,
    private val added: Map<String, Set<String>>,
    val verifySchema: (MarketSqlConnection) -> Unit,
) {
    fun extraColumns(table: String): Set<String> = added[table].orEmpty()

    companion object {
        val V1 = MarketStorageFormat(MarketDatasetSchema.VERSION, MarketDatasetSchema.FORMAT, MarketDatasetSchema.fingerprint,
            MarketDatasetSchema.statements, emptyMap()) { MarketDatasetSchema.verify(it) }
        val V2 = MarketStorageFormat(MarketDatasetSchemaV2.VERSION, MarketDatasetSchemaV2.FORMAT,
            MarketDatasetSchemaV2.fingerprint, MarketDatasetSchemaV2.statements, MarketDatasetSchemaV2.extraColumns) {
            MarketDatasetSchemaV2.verify(it)
        }
    }
}
