package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.storage.*

/** A query-only function over one connection, inside the caller's transaction. */
internal typealias DatasetQuery = (String, List<String?>) -> List<Map<String, String?>>

internal sealed class AuditResult {
    /**
     * Every stored row is accounted for by the ledger and the ledger agrees with the reference. heads[g] is the chain
     * head of generation g, heads[0] the genesis. operationApplied: the reference's pending operation is stored.
     * openSessions: sessions whose events hold no terminal one.
     */
    class Sound(val generation: Long, val heads: List<MarketFingerprint>, val operationApplied: Boolean,
        val rows: AuditedRows) : AuditResult()

    class Broken(val violation: MarketTrustFailure, val detail: String) : AuditResult()
}

/**
 * What the audited rows add up to. lastReceivedAt is the latest declared receipt time of any stored receipt.
 * evidenceRows counts what [DurableCapacity.evidenceRows] bounds.
 */
internal class AuditedRows(val openSessions: List<IngestSessionId>, val receipts: Long, val lastReceivedAt: MarketTimestamp?,
    val sessions: Long, val evidenceRows: Long)

/**
 * Authenticates a whole V2 database against a trusted reference. It reads every row: stored values must read back
 * exactly, every row must belong to exactly one committed generation, the digests recomputed from the rows must be the
 * ledger's, and the ledger chain must reach the reference's head. Nothing is repaired, and nothing the database says
 * about itself is believed without that chain.
 *
 * The caller provides one consistent transaction. Cost grows with the whole dataset.
 */
internal class LedgerAudit(private val query: DatasetQuery, private val maxGenerations: Long = MAX_GENERATIONS) {
    private class Violation(val failure: MarketTrustFailure, val detail: String) : RuntimeException(detail)

    private class Entry(val kind: OperationKind, val operationId: MarketFingerprint, val content: MarketFingerprint,
        val sessions: Long, val receipts: Long, val revisions: Long, val events: Long, val head: MarketFingerprint)

    private val columnCache = HashMap<String, List<ExactColumns.Column>>()

    private fun altered(detail: String): Nothing = throw Violation(MarketTrustFailure.EVIDENCE_ALTERED, detail)
    private fun missing(detail: String): Nothing = throw Violation(MarketTrustFailure.EVIDENCE_MISSING, detail)

    /** SQL failures propagate: a database that cannot be read has not been found altered. */
    fun run(reference: TrustedReference): AuditResult = try {
        audit(reference)
    } catch (violation: Violation) { AuditResult.Broken(violation.failure, violation.detail) }
    catch (failure: MarketStorageException) {
        if (failure.code != MarketStorageError.DATA_INTEGRITY_ERROR) throw failure
        AuditResult.Broken(MarketTrustFailure.EVIDENCE_ALTERED, failure.diagnostic)
    } catch (_: IllegalArgumentException) { AuditResult.Broken(MarketTrustFailure.EVIDENCE_ALTERED, "ROW_NOT_VALID") }

    private fun audit(reference: TrustedReference): AuditResult {
        val datasetId = reference.datasetId
        if (query("SELECT 1 AS found FROM pragma_encoding WHERE encoding='UTF-8'", emptyList()).isEmpty()) altered("ENCODING")
        val metadata = rows("market_metadata", "LIMIT 2").singleOrNull() ?: altered("METADATA")
        if (metadata["dataset_id"] != datasetId.value) {
            throw Violation(MarketTrustFailure.UNVERIFIABLE, "REFERENCE_FOR_ANOTHER_DATASET")
        }
        if (reference.schemaFingerprint != MarketDatasetSchemaV2.fingerprint) {
            throw Violation(MarketTrustFailure.UNVERIFIABLE, "REFERENCE_SCHEMA")
        }
        if (metadata["origin"] != reference.origin.name || metadata["format"] != MarketDatasetSchemaV2.FORMAT) altered("METADATA")
        if (query("PRAGMA integrity_check(1)", emptyList()).any { it.values.firstOrNull() != "ok" }) altered("SQLITE_STRUCTURE")
        if (query("SELECT \"table\" AS name FROM pragma_foreign_key_check LIMIT 1", emptyList()).isNotEmpty()) altered("FOREIGN_KEY")
        for (table in MarketDatasetSchemaV2.tables.keys) {
            val mistyped = columns(table).joinToString(" OR ") {
                "typeof(${it.name}) NOT IN ('${if (it.integer) "integer" else "text"}','null')"
            }
            if (query("SELECT 1 AS found FROM $table WHERE $mistyped LIMIT 1", emptyList()).isNotEmpty()) altered("STORAGE_CLASS")
        }

        val genesis = CommitLedger.genesis(datasetId, MarketDatasetSchemaV2.FORMAT, MarketDatasetSchemaV2.fingerprint,
            reference.origin)
        val entries = ledger(datasetId, genesis)
        val tail = entries.size.toLong()
        val heads = listOf(genesis) + entries.map { it.head }
        val anchor = reference.anchor
        if (tail < anchor.generation) throw Violation(MarketTrustFailure.ROLLED_BACK, "LEDGER_ENDS_BEFORE_REFERENCE")
        if (heads[anchor.generation.toInt()] != anchor.head) altered("HISTORY_DIFFERS_FROM_REFERENCE")
        var applied = false
        if (tail > anchor.generation) {
            val pending = reference.pending
            val last = entries.last()
            applied = pending != null && tail == anchor.generation + 1 && last.head == pending.target.head &&
                last.operationId == pending.operationId && last.content == pending.contentDigest
            // Data newer than the reference and not announced by it: an old reference, or writes outside the protocol.
            if (!applied) throw Violation(MarketTrustFailure.UNVERIFIABLE, "REFERENCE_BEHIND_DATA")
        }
        return AuditResult.Sound(tail, heads, applied, verifyRows(datasetId, entries))
    }

    private fun ledger(datasetId: DatasetId, genesis: MarketFingerprint): List<Entry> {
        val entries = ArrayList<Entry>()
        var previous = genesis
        while (true) {
            val page = rows("commit_ledger", "WHERE commit_ledger.generation>CAST(? AS INTEGER) " +
                "ORDER BY commit_ledger.generation LIMIT $PAGE", listOf(entries.size.toString()))
            for (row in page) {
                val generation = row.number("generation")
                if (generation != entries.size + 1L) missing("LEDGER_GAP")
                if (generation > maxGenerations) throw Violation(MarketTrustFailure.UNVERIFIABLE, "LEDGER_CAPACITY")
                val kind = OperationKind.valueOf(row.text("operation_kind"))
                val operation = MarketFingerprint(row.text("operation_id"))
                val content = MarketFingerprint(row.text("content_digest"))
                val counts = listOf("session_rows", "receipt_rows", "revision_rows", "event_rows").map { row.number(it) }
                if (MarketFingerprint(row.text("previous_head")) != previous) altered("LEDGER_CHAIN")
                if (operation != CommitLedger.operationId(datasetId, generation, previous, kind, content)) altered("LEDGER_OPERATION")
                val head = CommitLedger.head(datasetId, generation, kind, operation, previous, content, counts[0], counts[1],
                    counts[2], counts[3])
                if (MarketFingerprint(row.text("head")) != head) altered("LEDGER_HEAD")
                entries += Entry(kind, operation, content, counts[0], counts[1], counts[2], counts[3], head)
                previous = head
            }
            if (page.size < PAGE) return entries
        }
    }

    /** One table in generation order, a page at a time. */
    private inner class Cursor(private val table: String, private val keys: List<Pair<String, Boolean>>) {
        private var page: List<Map<String, String?>> = emptyList()
        private var at = 0
        private var last: Map<String, String?>? = null
        private var finished = false

        private fun fill() {
            if (at < page.size || finished) return
            val names = keys.joinToString(",") { "$table.${it.first}" }
            val after = last
            val where = if (after == null) "" else
                "WHERE ($names)>(${keys.joinToString(",") { if (it.second) "CAST(? AS INTEGER)" else "?" }}) "
            page = rows(table, "${where}ORDER BY $names LIMIT $PAGE",
                if (after == null) emptyList() else keys.map { after.getValue(it.first) })
            at = 0
            if (page.size < PAGE) finished = true
            page.lastOrNull()?.let { last = it }
        }

        /** The rows of exactly this generation. A row of an earlier one was already due, so it belongs to none. */
        fun take(generation: Long): List<Map<String, String?>> {
            val found = ArrayList<Map<String, String?>>()
            while (true) {
                fill()
                val row = page.getOrNull(at) ?: return found
                val stored = row.number("generation")
                if (stored < generation) altered("ROW_OUTSIDE_LEDGER")
                if (stored > generation) return found
                found += row
                at++
                if (found.size > PendingOperation.MAX_DIGESTS) altered("GENERATION_TOO_LARGE")
            }
        }

        fun exhausted(): Boolean { fill(); return at >= page.size }
    }

    private fun verifyRows(datasetId: DatasetId, entries: List<Entry>): AuditedRows {
        val sessionCursor = Cursor("ingest_sessions", listOf("generation" to true, "session_id" to false))
        val receiptCursor = Cursor("raw_receipts", listOf("generation" to true, "session_id" to false, "sequence" to true))
        val revisionCursor = Cursor("canonical_revisions", listOf("generation" to true, "revision_id" to false))
        val eventCursor = Cursor("session_events",
            listOf("generation" to true, "session_id" to false, "event_number" to true))
        val owners = HashMap<IngestSessionId, MarketSourceIdentity>()
        val received = HashMap<IngestSessionId, Long>()
        val events = HashMap<IngestSessionId, Long>()
        val open = LinkedHashSet<IngestSessionId>()
        var cited = 0L
        var flagged = 0L
        var stored = 0L
        var revised = 0L
        var lastReceived: MarketTimestamp? = null
        for ((index, entry) in entries.withIndex()) {
            val generation = index + 1L
            val sessions = sessionCursor.take(generation).map { row ->
                val id = IngestSessionId(row.text("session_id"))
                val source = MarketRowCodec.source(row)
                owners[id] = source
                id to FullEnvelope.session(datasetId, id, source)
            }
            val receipts = receiptCursor.take(generation).map { row ->
                val event = receipt(row)
                val position = event.ingestPosition
                val expected = received.getOrDefault(position.session, 0L)
                if (position.sequence.value != expected) missing("RECEIPT_SEQUENCE")
                received[position.session] = expected + 1
                if (owners[position.session] != event.source) altered("SOURCE_OWNERSHIP")
                val digest = FullEnvelope.receipt(datasetId, event)
                if (row["envelope_fp"] != digest.hex) altered("RECEIPT_ENVELOPE")
                stored++
                lastReceived = maxOf(lastReceived ?: event.receivedAt, event.receivedAt)
                position to digest
            }
            val revisions = revisionCursor.take(generation).map { row ->
                val bar = revision(row)
                cited += bar.evidence.references.size
                flagged += bar.evidence.qualityFlags.size
                val digest = FullEnvelope.revision(datasetId, bar)
                if (row["envelope_fp"] != digest.hex) altered("REVISION_ENVELOPE")
                revised++
                bar.revisionIdentity to digest
            }
            val journal = eventCursor.take(generation).map { row ->
                val session = IngestSessionId(row.text("session_id"))
                val number = row.number("event_number")
                val kind = SessionEventKind.valueOf(row.text("kind"))
                val claimed = row.timestamp("claimed")
                val expected = events.getOrDefault(session, 0L)
                if (number != expected) missing("EVENT_SEQUENCE")
                events[session] = expected + 1
                if (kind == SessionEventKind.STARTED) open.add(session)
                if (kind.terminal) open.remove(session)
                val digest = FullEnvelope.sessionEvent(datasetId, session, number, kind.name, claimed, row.text("detail"))
                if (row["envelope_fp"] != digest.hex) altered("EVENT_ENVELOPE")
                Triple(session, number, digest)
            }
            val counts = listOf(sessions.size.toLong() to entry.sessions, receipts.size.toLong() to entry.receipts,
                revisions.size.toLong() to entry.revisions, journal.size.toLong() to entry.events)
            if (counts.any { it.first < it.second }) missing("GENERATION_ROWS")
            if (counts.any { it.first > it.second }) altered("GENERATION_ROWS")
            if (LedgerContent(sessions, receipts, revisions, journal).digest != entry.content) altered("GENERATION_CONTENT")
        }
        if (!sessionCursor.exhausted() || !receiptCursor.exhausted() || !revisionCursor.exhausted() || !eventCursor.exhausted()) {
            altered("ROW_OUTSIDE_LEDGER")
        }
        fun count(table: String) = query("SELECT COUNT(*) AS amount FROM $table", emptyList()).single().number("amount")
        if (count("bar_lineage") != cited || count("bar_quality_flags") != flagged) altered("LINEAGE_ROWS")
        if (count("session_high_water") != owners.size.toLong()) altered("HIGH_WATER")
        for (session in owners.keys) {
            val water = rows("session_high_water", "WHERE session_id=?", listOf(session.value)).singleOrNull()
                ?: altered("HIGH_WATER")
            val expected = received[session]?.let { it - 1 }
            if (water["sequence"] != expected?.toString()) altered("HIGH_WATER")
        }
        // Every session holds exactly one high water row, established above.
        return AuditedRows(open.toList(), stored, lastReceived, owners.size.toLong(),
            2L * owners.size + stored + revised + cited + flagged)
    }

    private fun receipt(row: Map<String, String?>): RawMarketEventEnvelope =
        MarketRowCodec.raw(row.filterKeys { it !in MarketDatasetSchemaV2.extraColumns.getValue("raw_receipts") })

    private fun revision(row: Map<String, String?>): CanonicalMarketBar {
        val id = row.text("revision_id")
        val references = rows("bar_lineage", "WHERE revision_id=? ORDER BY bar_lineage.session_id,bar_lineage.sequence " +
            "LIMIT $LINEAGE_LIMIT", listOf(id)).map { lineage ->
            val cited = rows("raw_receipts", "WHERE session_id=? AND sequence=?",
                listOf(lineage.text("session_id"), lineage.text("sequence"))).singleOrNull() ?: missing("CITED_RECEIPT")
            val reference = receipt(cited).reference()
            if (lineage != MarketRowCodec.lineage(id, reference)) altered("LINEAGE_CONTENT")
            reference
        }
        val flags = rows("bar_quality_flags", "WHERE revision_id=? ORDER BY bar_quality_flags.flag LIMIT $PAGE", listOf(id))
            .map { BarQualityFlag.valueOf(it.text("flag")) }
        if (references.isEmpty()) missing("LINEAGE")
        return MarketRowCodec.bar(row.filterKeys { it !in MarketDatasetSchemaV2.extraColumns.getValue("canonical_revisions") },
            BarEvidence(references, flags))
    }

    private fun columns(table: String): List<ExactColumns.Column> = columnCache.getOrPut(table) {
        query("SELECT name,type FROM pragma_table_info(?)", listOf(table))
            .map { ExactColumns.Column(it.text("name"), it.text("type") == "INTEGER") }
            .also { if (it.isEmpty()) altered("COLUMNS") }
    }

    /** Exact rows of every column. A value that cannot be read exactly is a violation. */
    private fun rows(table: String, clause: String, arguments: List<String?> = emptyList()): List<Map<String, String?>> {
        val selected = columns(table)
        return query("SELECT ${ExactColumns.selectList(selected, table)} FROM $table $clause", arguments).map {
            val read = ExactColumns.read(selected, it)
            if (!read.readable) altered("UNREADABLE_$table")
            read.values
        }
    }

    companion object {
        const val PAGE = 256
        /** One more than a revision may cite, so an excess changes the digest and is refused. */
        private const val LINEAGE_LIMIT = 513
        /** A longer ledger is not verified, so it is not used. */
        const val MAX_GENERATIONS = 1_000_000L

        /** The newest ledger entry, or the genesis. Used to fence writes between full audits. */
        fun tail(query: DatasetQuery, genesis: MarketFingerprint): ReferenceAnchor {
            val row = query("SELECT generation,CASE WHEN typeof(head)='text' AND length(head)=64 THEN head END AS head " +
                "FROM commit_ledger ORDER BY commit_ledger.generation DESC LIMIT 1", emptyList()).singleOrNull()
                ?: return ReferenceAnchor(0, genesis)
            return ReferenceAnchor(row.number("generation"), MarketFingerprint(row.text("head")))
        }
    }
}

/**
 * Admits a read of a V2 dataset only when the state its transaction sees is exactly the one the trusted reference
 * holds. Runs a full audit inside that transaction every time. An unresolved operation refuses the read, so a reader can
 * be refused while a write is in flight and should try again.
 */
internal class TrustedReadGate(private val references: TrustedReferenceSource, private val datasetId: DatasetId,
    private val maxGenerations: Long = LedgerAudit.MAX_GENERATIONS) : MarketReadGate {
    private var newestRevision = 0L

    override fun admit(query: DatasetQuery): MarketTrustAttestation {
        fun refuse(failure: MarketTrustFailure, detail: String): Nothing = throw MarketTrustException(failure, detail)
        // The audit and the selections after it see one state only while no writer can commit during the transaction.
        // Every rollback journal mode locks that way; write ahead logging does not.
        val journal = query("PRAGMA journal_mode", emptyList()).singleOrNull()?.values?.singleOrNull()
        if (journal == null || journal.equals("wal", ignoreCase = true)) refuse(MarketTrustFailure.UNVERIFIABLE, "JOURNAL_MODE")
        val reference = when (val loaded = references.load()) {
            is ReferenceLoad.Loaded -> loaded.reference
            ReferenceLoad.Missing -> refuse(MarketTrustFailure.UNVERIFIABLE, "REFERENCE_MISSING")
            is ReferenceLoad.Unverifiable -> refuse(MarketTrustFailure.UNVERIFIABLE, loaded.problem.name)
        }
        if (reference.datasetId != datasetId) refuse(MarketTrustFailure.UNVERIFIABLE, "REFERENCE_FOR_ANOTHER_DATASET")
        // Within this process a reference never moves back. Across restarts nothing here can tell.
        synchronized(this) {
            if (reference.revision < newestRevision) refuse(MarketTrustFailure.ROLLED_BACK, "REFERENCE_WENT_BACK")
            newestRevision = reference.revision
        }
        if (reference.pending != null) refuse(MarketTrustFailure.RECONCILIATION_REQUIRED, "OPERATION_PENDING")
        return when (val audit = LedgerAudit(query, maxGenerations).run(reference)) {
            is AuditResult.Broken -> refuse(audit.violation, audit.detail)
            is AuditResult.Sound -> MarketTrustAttestation(audit.generation,
                { generation -> if (generation in 0..audit.generation) audit.heads[generation.toInt()] else null },
                reference.origin == DatasetOrigin.NATIVE)
        }
    }
}
