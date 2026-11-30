package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*

/**
 * The verified-read boundary of [MarketHistoryRepository]. A query that filters by stored values cannot notice a row
 * whose damaged values no longer match it, so every row of a declared scope is read and judged first, inside the same
 * read transaction as the selection that follows. A scope that cannot be verified is not answered.
 *
 * Two scopes. [dataset] is every row of the six evidence tables, for answers about what is stored now. [pinned] is the
 * pinned session prefixes of a specification and the stored revisions of that evidence, for answers that evidence added
 * later must not change.
 *
 * It establishes what V1 makes verifiable: stored values read back exactly and rehydrate, ownership holds and a stored
 * revision matches the receipts it cites. It does not establish that anything stored is authentic: V1 protects neither
 * the times of a receipt that no revision cites nor the existence of a session whose every row was deleted.
 */
internal class VerifiedScope(private val limits: HistoryLimits) {
    sealed class Evidence {
        /** minutes: for each minute with pinned bar receipts inside the bounds, how many there are. */
        class Verified(val minutes: Map<MinuteId, Int>) : Evidence()
        class Refused(val result: HistoryResult<Nothing>) : Evidence()
    }

    /**
     * Whole dataset: every session and its high water, every receipt, every revision with its lineage and flags, then the
     * ownership between tables and SQLite's own structure check. null: verified. Nothing is repaired.
     */
    fun dataset(view: MarketReadView): HistoryResult<Nothing>? {
        val stored = view.tableCounts()
        if (stored.sessions + stored.highWaterRows + stored.receipts + stored.revisions + stored.lineage + stored.flags >
            limits.maxVerifiedRows) return HistoryResult.CapacityExceeded(HistoryCapacity.VERIFIED_ROWS)
        unowned(view)?.let { return it }
        val sources = HashMap<String, MarketSourceIdentity>()
        traverse(stored.sessions, view::sessionScan) { row ->
            val session = storedSession(row)
            if (session == null) badSession(row) else if (!consistent(view, row.sessionId, session.highWater)) badPrefix(row)
            else { sources[row.sessionId] = session.source; null }
        }?.let { return it }
        traverse(stored.receipts, view::receiptScan) { row ->
            val event = row.event
            if (event == null) corrupt(row) else if (sources[row.sessionId] != event.source) {
                failure(MinuteGroupVerifier.finding(IntegrityReason.SOURCE_MISMATCH, event))
            } else null
        }?.let { return it }
        traverse(stored.revisions, view::revisionRowScan, ::damaged)?.let { return it }
        // A high water without its session, lineage or flags without their rows, and a parent that is not stored.
        val (structure, ownership) = view.structuralProblems(1)
        if (ownership > 0) return failure(IntegrityFinding(IntegrityReason.FOREIGN_KEY))
        return if (structure > 0) structural() else null
    }

    /**
     * Pinned scope: every receipt of every pinned prefix, read by position so that none can be passed over, then every
     * stored revision that cites one of them or belongs to one of their minutes. [receipt] sees each verified receipt in
     * session and sequence order and may refuse. Sessions must have been checked against the specification first.
     */
    fun pinned(view: MarketReadView, spec: DatasetSnapshotSpec,
        receipt: (RawMarketEventEnvelope) -> HistoryResult<Nothing>?): Evidence {
        val positions = spec.scope.highWater
        var total = 0L
        for (position in positions) {
            val through = position.sequence.value
            if (through >= limits.maxVerifiedRows || total + through + 1 > limits.maxVerifiedRows) {
                return Evidence.Refused(HistoryResult.CapacityExceeded(HistoryCapacity.VERIFIED_ROWS))
            }
            total += through + 1
        }
        val minutes = LinkedHashMap<MinuteId, Int>()
        val bars = LinkedHashMap<MinuteId, RawMarketEventEnvelope>()
        for (position in positions) {
            val session = position.session.value
            val source = view.session(session)?.source
            var expected = 0L
            do {
                val rows = view.prefixReceipts(session, expected - 1, position.sequence.value, CHUNK)
                for (row in rows) {
                    val event = row.event ?: return Evidence.Refused(corrupt(row))
                    if (event.ingestPosition != IngestPosition(position.session, IngestSequence(expected))) {
                        return Evidence.Refused(failure(IntegrityFinding(IntegrityReason.SESSION_PREFIX, safeSession(session))))
                    }
                    if (event.source != source) {
                        return Evidence.Refused(failure(MinuteGroupVerifier.finding(IntegrityReason.SOURCE_MISMATCH, event)))
                    }
                    expected++
                    if (inBounds(spec, event) && !versioned(spec, event)) {
                        return Evidence.Refused(failure(MinuteGroupVerifier.finding(IntegrityReason.UNSUPPORTED_VERSION, event)))
                    }
                    if (event.payload is RawMarketPayload.Bar) {
                        val minute = minuteOf(event)
                        bars[minute] = event
                        if (inBounds(spec, event)) minutes[minute] = (minutes[minute] ?: 0) + 1
                    }
                    receipt(event)?.let { return Evidence.Refused(it) }
                }
            } while (rows.size == CHUNK)
            if (expected != position.sequence.value + 1) {
                return Evidence.Refused(failure(IntegrityFinding(IntegrityReason.SESSION_PREFIX, safeSession(session))))
            }
        }
        for (position in positions) citedRevisions(view, position)?.let { return Evidence.Refused(it) }
        for (event in bars.values) minuteRevisions(view, event)?.let { return Evidence.Refused(it) }
        return Evidence.Verified(minutes)
    }

    /**
     * Provider native identity conflicts among the receipts of a scope that the cutoff can see. Any such conflict that
     * involves a selected receipt refuses the read: which content the provider meant cannot be known. Repeated receipts
     * of one content, and receipts without a provider identity, are never a conflict. The receipts must have been
     * verified in this read transaction.
     */
    fun providerConflicts(view: MarketReadView, cutoff: MarketTimestamp, inScope: (RawMarketEventEnvelope) -> Boolean,
        selected: (RawMarketEventEnvelope) -> Boolean): HistoryResult<Nothing>? {
        val rows = view.conflictingProviderReceipts(MarketReadView.MAX_ROWS_PER_QUERY)
        if (rows.isEmpty()) return null
        val visible = ArrayList<RawMarketEventEnvelope>()
        for (row in rows) {
            val event = row.event ?: return corrupt(row)
            if (inScope(event) && MarketAvailability.isVisible(event.availableAt, cutoff)) visible += event
        }
        // More rows than one query holds cannot all be judged, so none of the scope is called clean.
        val unjudged = rows.size == MarketReadView.MAX_ROWS_PER_QUERY
        val log = FindingLog(limits.maxRetainedFindings)
        for (group in visible.groupBy { it.eventIdentity }.values) {
            if (group.map { it.contentFingerprint }.distinct().size > 1 && (unjudged || group.any(selected))) {
                log.add(MinuteGroupVerifier.finding(IntegrityReason.PROVIDER_ID_CONFLICT, group.firstOrNull(selected)
                    ?: group.first()))
            }
        }
        if (unjudged && log.total == 0L) log.add(IntegrityFinding(IntegrityReason.PROVIDER_ID_CONFLICT))
        return if (log.total > 0) log.failure() else null
    }

    /** Every revision that cites a receipt of this prefix must still be exactly what those receipts support. */
    private fun citedRevisions(view: MarketReadView, position: IngestPosition): HistoryResult<Nothing>? {
        var after: String? = null
        var seen = 0
        do {
            val ids = view.citingRevisions(position.session.value, position.sequence.value, after, CHUNK)
            for (id in ids) {
                if (id == null) return failure(IntegrityFinding(IntegrityReason.CORRUPT_REVISION))
                if (++seen > limits.maxVerifiedRows) return HistoryResult.CapacityExceeded(HistoryCapacity.VERIFIED_ROWS)
                val row = view.revisionById(id)
                    ?: return failure(IntegrityFinding(IntegrityReason.LINEAGE_MISMATCH, position.session.value))
                damaged(row)?.let { return it }
                after = id
            }
        } while (ids.size == CHUNK)
        return null
    }

    /** The stored chain of a minute with pinned evidence, found by its logical identity. */
    private fun minuteRevisions(view: MarketReadView, event: RawMarketEventEnvelope): HistoryResult<Nothing>? {
        // A bar that does not start on a minute has no logical minute; its replay reports it.
        if (!BarInterval.ONE_MINUTE.isBoundary(event.eventTime)) return null
        val logical = LogicalBarIdentity(event.instrument, event.source, BarInterval.ONE_MINUTE, event.eventTime)
        val rows = view.revisions(StoredRevisionGroup(logical.fingerprint.hex, 1, 1), MarketReadView.MAX_LINEAGE + 1)
        if (rows.size > MarketReadView.MAX_LINEAGE) return HistoryResult.CapacityExceeded(HistoryCapacity.MINUTE_REVISIONS)
        for (row in rows) damaged(row)?.let { return it }
        return null
    }

    /**
     * Judges every row of one table. Bounded by the stored row count, so a traversal that repeats or passes over a row is
     * itself a failure rather than an endless or a partial pass.
     */
    private fun <T> traverse(stored: Long, page: (Long?, Int) -> List<Anchored<T>>,
        judge: (T) -> HistoryResult<Nothing>?): HistoryResult<Nothing>? {
        var after: Long? = null
        var judged = 0L
        do {
            val rows = page(after, CHUNK)
            for (row in rows) {
                if (++judged > stored) return structural()
                judge(row.item)?.let { return it }
                after = row.anchor
            }
        } while (rows.size == CHUNK)
        return if (judged == stored) null else structural()
    }

    /** A stored revision must read exactly, rehydrate from the receipts it cites and hold lineage that matches them. */
    private fun damaged(row: StoredRevisionRow): HistoryResult<Nothing>? {
        val matching = row.lineage.all { reference ->
            val event = reference.receipt?.event
            event != null && reference.contentFingerprint == event.contentFingerprint.hex &&
                reference.parserVersion == event.parserVersion.value.toLong() &&
                reference.schemaVersion == event.schemaVersion.value.toLong()
        }
        val foreign = row.lineage.any { reference ->
            val event = reference.receipt?.event
            event != null && StoredSeriesKey.of(event.instrument, event.source) != row.series
        }
        val reason = if (!matching) IntegrityReason.LINEAGE_MISMATCH
            else if (row.bar != null) return null
            else if (row.readable && foreign) IntegrityReason.SOURCE_MISMATCH else IntegrityReason.CORRUPT_REVISION
        return failure(IntegrityFinding(reason, revisionId = row.revisionId.takeIf(FINGERPRINT::matches),
            instrumentFingerprint = row.series.identity()?.first?.fingerprint?.hex))
    }

    /** null unless every column reads back exactly: only such a row may be listed, selected or position a page. */
    fun storedSession(row: StoredSessionRow): StoredSession? {
        val source = row.source
        if (source == null || !row.recorded || !row.textIdentity || !row.readableHighWater) return null
        return try { StoredSession(IngestSessionId(row.sessionId), source, row.highWater?.let(::IngestSequence)) }
        catch (_: DatasetValidationException) { null }
    }

    /** A receipt filed under no session, or under a session of another source, refuses the whole read. */
    private fun unowned(view: MarketReadView): HistoryResult<Nothing>? = view.unownedReceipt()?.let { row ->
        val registered = row.sessionId.isNotEmpty() && view.session(row.sessionId) != null
        failure(IntegrityFinding(if (registered) IntegrityReason.SOURCE_MISMATCH else IntegrityReason.FOREIGN_KEY,
            safeSession(row.sessionId), row.sequence, contentFingerprint = row.contentFingerprint))
    }

    /** A session without a high-water holds no receipt; one with it holds exactly its readable prefix. */
    private fun consistent(view: MarketReadView, sessionId: String, water: IngestSequence?): Boolean {
        val prefix = view.prefix(sessionId, Long.MAX_VALUE)
        return if (water == null) prefix.count == 0L && !prefix.mistyped else prefix.intact(water.value)
    }

    fun failure(finding: IntegrityFinding) = HistoryResult.IntegrityFailure(listOf(finding), 1L)
    private fun structural() = failure(IntegrityFinding(IntegrityReason.SQLITE_STRUCTURE))
    /** An identifier that could not be read exactly is empty and is not reported. */
    private fun safeSession(id: String) = id.takeIf { it.isNotEmpty() && it.length <= MAX_REPORTED_ID }
    fun badSession(row: StoredSessionRow) = failure(IntegrityFinding(
        if (row.textIdentity && row.source != null && (!row.recorded || !row.readableHighWater)) IntegrityReason.SESSION_PREFIX
        else IntegrityReason.SESSION_IDENTITY, safeSession(row.sessionId)))
    private fun badPrefix(row: StoredSessionRow) =
        failure(IntegrityFinding(IntegrityReason.SESSION_PREFIX, safeSession(row.sessionId)))
    fun corrupt(row: StoredReceiptRow) = failure(IntegrityFinding(IntegrityReason.CORRUPT_RECEIPT,
        safeSession(row.sessionId), row.sequence, contentFingerprint = row.contentFingerprint))

    private companion object {
        const val CHUNK = 256
        const val MAX_REPORTED_ID = 128
        val FINGERPRINT = Regex("[0-9a-f]{64}")
    }
}
