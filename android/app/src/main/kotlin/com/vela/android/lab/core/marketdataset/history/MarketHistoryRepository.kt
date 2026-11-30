package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*

/**
 * The read-only history boundary. It holds a [MarketDatasetReader] and nothing that can write: no store, ingestor,
 * batch or SQL. Historical reads are bounded by explicit session high-water marks as well as an availability cutoff,
 * because a cutoff alone does not identify stored history: a later write may declare an earlier availability.
 * Canonical history is always reconstructed from raw evidence, never taken from the latest stored revision.
 * The caller opens and closes the reader.
 *
 * An answer is Complete or Partial only after its declared scope passed [VerifiedScope] in the same read transaction:
 *
 * - sessions, instruments, storedRange, capture: the whole dataset as stored at that moment.
 * - receipts, barHistory: the pinned session prefixes of the specification and the stored revisions of that evidence.
 *   barHistory also requires the stored chains to still establish the history it replays.
 * - load: the pinned selection of the snapshot, proven by its two digests. It says nothing about other rows.
 *
 * Complete means nothing of the declared scope was left out. It never means the provider data is complete, that stored
 * times are authentic (V1) or that training or trading is permitted.
 *
 * receipts and barHistory take a specification and are [ReadGuarantee.BOUNDS_ONLY]. capture, load and verifiedReceipts
 * are [ReadGuarantee.VERIFIED_SNAPSHOT]. A snapshot read refuses a receipt whose content or times changed since capture;
 * a bounds read cannot know that on V1.
 *
 * A receipt in scope that shares a provider native identity with a different content refuses the read: bars through
 * their replay, quotes and trades through the same rule.
 *
 * Every call verifies its scope again. [verified] verifies once for many reads: they share one read transaction, so what
 * was verified is exactly what is then selected. On a rollback journal database no writer can commit meanwhile.
 *
 * Over a dataset with a trusted reference every read, or verified context, first authenticates the whole dataset
 * against it, inside the same transaction.
 */
class MarketHistoryRepository(private val reader: MarketDatasetReader, private val limits: HistoryLimits = HistoryLimits()) {
    private val scope = VerifiedScope(limits)

    /** What one verified context already established inside its read transaction. */
    private class Memo {
        var datasetVerified = false
        val pinned = HashMap<String, Map<MinuteId, Int>>()
        val judged = HashSet<String>()
        val loaded = HashMap<MarketFingerprint, SnapshotHistory>()
    }

    /** One read transaction. owner binds the cursors it produces. */
    private class Boundary(val view: MarketReadView, val owner: Any, val memo: Memo?)

    /**
     * Runs [block] inside one read transaction with one shared verification. The context and its cursors end with the
     * block. An exception thrown by the block is reported as a failed read.
     */
    fun <T> verified(block: (VerifiedHistory) -> T): HistoryResult<T> = reading { view ->
        val context = VerifiedHistory(view)
        try { HistoryResult.Complete(block(context)) } finally { context.expire() }
    }

    /** The reads of one verified context: the repository's own, over one transaction. */
    inner class VerifiedHistory internal constructor(view: MarketReadView) {
        private var boundary: Boundary? = Boundary(view, Any(), Memo())

        /** The dataset and format everything in this context is bound to. */
        val identity: DatasetIdentity = DatasetIdentity(reader.datasetId, view.schemaFingerprint, view.databaseVersion)

        /** The trusted state this context authenticated when it started; null without a trusted reference (V1). */
        val trustedState: SnapshotAnchor? = view.attestation?.let { trust ->
            trust.headAt(trust.generation)?.let { SnapshotAnchor(trust.generation, it) }
        }

        internal fun expire() { boundary = null }

        private fun <T> within(read: (Boundary) -> HistoryResult<T>): HistoryResult<T> =
            boundary?.let(read) ?: HistoryResult.Unavailable(HistoryUnavailableReason.DATASET_CLOSED)

        fun sessions(cursor: HistoryCursor? = null,
            limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<StoredSession>> =
            within { sessions(it, cursor, limit) }
        fun instruments(cursor: HistoryCursor? = null,
            limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<StoredInstrument>> =
            within { instruments(it, cursor, limit) }
        fun storedRange(source: MarketSourceIdentity): HistoryResult<HistorySpan> = within { storedRange(it, source) }
        fun receipts(bounds: DatasetSnapshotSpec, cursor: HistoryCursor? = null,
            limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<RawMarketEventEnvelope>> =
            within { receipts(it, bounds, cursor, limit) }
        fun barHistory(bounds: DatasetSnapshotSpec, cursor: HistoryCursor? = null,
            limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<MinuteRevisions>> =
            within { barHistory(it, bounds, cursor, limit) }
        fun capture(request: SnapshotRequest): HistoryResult<SnapshotHistory> =
            capture(request) { block -> within(block) }
        fun load(snapshot: MarketSnapshot): HistoryResult<SnapshotHistory> = within { load(it, snapshot) }
        fun verifiedReceipts(snapshot: MarketSnapshot, cursor: HistoryCursor? = null,
            limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<RawMarketEventEnvelope>> =
            within { verifiedReceipts(it, snapshot, cursor, limit) }
    }

    private fun <T> once(block: (Boundary) -> HistoryResult<T>): HistoryResult<T> =
        reading { view -> block(Boundary(view, reader, null)) }

    private fun datasetProblem(boundary: Boundary): HistoryResult<Nothing>? {
        if (boundary.memo?.datasetVerified == true) return null
        return scope.dataset(boundary.view).also { if (it == null) boundary.memo?.datasetVerified = true }
    }

    fun identity(): HistoryResult<DatasetIdentity> = reading { view ->
        HistoryResult.Complete(DatasetIdentity(reader.datasetId, view.schemaFingerprint, view.databaseVersion))
    }

    /**
     * Session prefixes as committed now, in session order. A continuation is refused once the dataset changed, so
     * pages of one listing never mix two states: start the listing again.
     */
    fun sessions(cursor: HistoryCursor? = null, limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<StoredSession>> =
        once { sessions(it, cursor, limit) }

    private fun sessions(within: Boundary, cursor: HistoryCursor?, limit: Int): HistoryResult<HistoryPage<StoredSession>> {
        val held = if (cursor == null) null
            else (cursor as? HistoryCursor.Sessions)?.takeIf { it.owner === within.owner } ?: return invalid()
        if (!validPage(limit)) return invalid()
        val view = within.view
        val boundary = view.boundary()
        if (held != null && held.boundary != boundary) return invalid()
        datasetProblem(within)?.let { return it }
        val rows = view.sessionPage(held?.after, limit + 1)
        // Only a row that read back exactly may be listed or position the next page.
        val items = rows.take(limit).map { scope.storedSession(it) ?: return scope.badSession(it) }
        return page(items, if (rows.size > limit) HistoryCursor.Sessions(within.owner, boundary, rows[limit - 1].sessionId) else null)
    }

    /** Series stored now, with the first and last event instant of each. Continuations behave as for [sessions]. */
    fun instruments(cursor: HistoryCursor? = null, limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<StoredInstrument>> =
        once { instruments(it, cursor, limit) }

    private fun instruments(within: Boundary, cursor: HistoryCursor?,
        limit: Int): HistoryResult<HistoryPage<StoredInstrument>> {
        val held = if (cursor == null) null
            else (cursor as? HistoryCursor.Instruments)?.takeIf { it.owner === within.owner } ?: return invalid()
        if (!validPage(limit)) return invalid()
        val view = within.view
        val boundary = view.boundary()
        if (held != null && held.boundary != boundary) return invalid()
        datasetProblem(within)?.let { return it }
        val keys = view.seriesPage(held?.after, limit + 1)
        val items = keys.take(limit).map { key ->
            val identity = key.identity()
            val first = view.seriesBound(key, last = false)
            val last = view.seriesBound(key, last = true)
            if (identity == null || first == null || last == null) {
                return scope.failure(IntegrityFinding(IntegrityReason.CORRUPT_RECEIPT))
            }
            StoredInstrument(identity.first, identity.second, first, last)
        }
        return page(items, if (keys.size > limit) HistoryCursor.Instruments(within.owner, boundary, keys[limit - 1]) else null)
    }

    /** First and last bar event instant committed now for one source. Not part of any snapshot. */
    fun storedRange(source: MarketSourceIdentity): HistoryResult<HistorySpan> = once { storedRange(it, source) }

    private fun storedRange(within: Boundary, source: MarketSourceIdentity): HistoryResult<HistorySpan> {
        val view = within.view
        datasetProblem(within)?.let { return it }
        var first: MarketTimestamp? = null
        var last: MarketTimestamp? = null
        var total = 0L
        var committed = 0
        var after: String? = null
        do {
            val rows = view.sessionPage(after, CHUNK)
            for (row in rows) {
                after = row.sessionId
                total++
                val stored = scope.storedSession(row) ?: return scope.badSession(row)
                val water = stored.highWater
                if (stored.source != source || water == null) continue
                if (++committed > limits.maxSessions) return HistoryResult.CapacityExceeded(HistoryCapacity.SESSIONS)
                view.sessionBarBound(row.sessionId, water.value, last = false)?.let { first = minOf(first ?: it, it) }
                view.sessionBarBound(row.sessionId, water.value, last = true)?.let { last = maxOf(last ?: it, it) }
            }
        } while (rows.size == CHUNK)
        val start = first
        val end = last
        return if (start != null && end != null) HistoryResult.Complete(HistorySpan(start, end))
        else HistoryResult.Unavailable(when {
            total == 0L -> HistoryUnavailableReason.EMPTY_DATASET
            committed == 0 -> HistoryUnavailableReason.NO_COMMITTED_EVIDENCE
            else -> HistoryUnavailableReason.NO_MATCHING_EVIDENCE
        })
    }

    /**
     * Raw receipts inside the bounds, ordered by session and sequence. Every page first verifies every receipt of the
     * pinned prefixes, so none can be left out by the values it is selected by. [ReadGuarantee.BOUNDS_ONLY].
     */
    fun receipts(bounds: DatasetSnapshotSpec, cursor: HistoryCursor? = null,
        limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<RawMarketEventEnvelope>> =
        once { receipts(it, bounds, cursor, limit) }

    private fun receipts(within: Boundary, bounds: DatasetSnapshotSpec, cursor: HistoryCursor?,
        limit: Int): HistoryResult<HistoryPage<RawMarketEventEnvelope>> {
        val query = bounds.specFingerprint.hex
        val start = if (cursor == null) HistoryCursor.Receipts(within.owner, query, 0, -1L)
            else (cursor as? HistoryCursor.Receipts)?.takeIf { it.owner === within.owner && it.query == query } ?: return invalid()
        if (!validPage(limit)) return invalid()
        val view = within.view
        boundsProblem(view, bounds)?.let { return it }
        val order = bounds.scope.highWater.withIndex().associate { (index, position) -> position.session to index }
        val items = ArrayList<RawMarketEventEnvelope>()
        var next: HistoryCursor? = null
        var scanned = 0
        // The page is filled from verified receipts; the verification itself never stops with it.
        fun offer(event: RawMarketEventEnvelope) {
            val index = order.getValue(event.ingestPosition.session)
            val sequence = event.ingestPosition.sequence.value
            val follows = index > start.session || (index == start.session && sequence > start.afterSequence)
            if (next == null && follows && event.eventTime in bounds.eventTimeRange &&
                MarketAvailability.isVisible(event.availableAt, bounds.availabilityCutoff)) {
                scanned++
                if (inBounds(bounds, event)) items += event
                if (items.size == limit || scanned >= limits.maxScannedPerPage) {
                    next = HistoryCursor.Receipts(within.owner, query, index, sequence)
                }
            }
        }
        if (within.memo?.pinned?.containsKey(query) != true) {
            when (val verified = pinned(within, bounds) { offer(it) }) {
                is Pinned.Refused -> return verified.result
                is Pinned.Verified -> Unit
            }
        } else {
            // Already verified in this transaction: read the pinned positions from the continuation on.
            var index = start.session
            while (next == null && index < bounds.scope.highWater.size) {
                val position = bounds.scope.highWater[index]
                var after = if (index == start.session) start.afterSequence else -1L
                do {
                    val rows = view.prefixReceipts(position.session.value, after, position.sequence.value, CHUNK)
                    for (row in rows) {
                        val event = row.event ?: return scope.corrupt(row)
                        after = event.ingestPosition.sequence.value
                        offer(event)
                    }
                } while (next == null && rows.size == CHUNK)
                index++
            }
        }
        return page(items, next)
    }

    private sealed class Pinned {
        class Verified(val minutes: Map<MinuteId, Int>) : Pinned()
        class Refused(val result: HistoryResult<Nothing>) : Pinned()
    }

    /** The pinned scope of a specification, verified once per transaction in a verified context. */
    private fun pinned(within: Boundary, bounds: DatasetSnapshotSpec,
        receipt: (RawMarketEventEnvelope) -> Unit): Pinned {
        val query = bounds.specFingerprint.hex
        within.memo?.pinned?.get(query)?.let { return Pinned.Verified(it) }
        val minutes = when (val verified = scope.pinned(within.view, bounds) { receipt(it); null }) {
            is VerifiedScope.Evidence.Refused -> return Pinned.Refused(verified.result)
            is VerifiedScope.Evidence.Verified -> verified.minutes
        }
        scope.providerConflicts(within.view, bounds.availabilityCutoff, { isPinned(bounds, it) }, { inBounds(bounds, it) })
            ?.let { return Pinned.Refused(it) }
        within.memo?.pinned?.put(query, minutes)
        return Pinned.Verified(minutes)
    }

    /**
     * Canonical history by minute, reconstructed from the raw evidence inside the bounds. Every page first verifies the
     * pinned evidence and judges every minute of the scope against the stored revisions: a history that storage no longer
     * establishes is a failure, never an older price or an empty page. [ReadGuarantee.BOUNDS_ONLY].
     */
    fun barHistory(bounds: DatasetSnapshotSpec, cursor: HistoryCursor? = null,
        limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<MinuteRevisions>> =
        once { barHistory(it, bounds, cursor, limit) }

    private fun barHistory(within: Boundary, bounds: DatasetSnapshotSpec, cursor: HistoryCursor?,
        limit: Int): HistoryResult<HistoryPage<MinuteRevisions>> {
        val query = bounds.specFingerprint.hex
        val start = if (cursor == null) HistoryCursor.Minutes(within.owner, query, 0, null, 0L)
            else (cursor as? HistoryCursor.Minutes)?.takeIf { it.owner === within.owner && it.query == query } ?: return invalid()
        if (!validPage(limit)) return invalid()
        val view = within.view
        boundsProblem(view, bounds)?.let { return it }
        val minutes = when (val verified = pinned(within, bounds) { }) {
            is Pinned.Refused -> return verified.result
            is Pinned.Verified -> verified.minutes
        }
        val series = seriesOf(bounds.scope)
        val order = series.withIndex().associate { (index, pair) -> StoredSeriesKey.of(pair.first, pair.second) to index }
        val items = ArrayList<MinuteRevisions>()
        var next: HistoryCursor? = null
        var scanned = 0
        // Judged once per transaction: every minute of the scope, not only those of the page.
        val judgeAll = within.memo?.judged?.contains(query) != true
        for (minute in minutes.keys.sortedWith(compareBy({ order.getValue(it.series) }, { it.second }, { it.nano }))) {
            val index = order.getValue(minute.series)
            val after = start.afterSecond
            val follows = index > start.series || (index == start.series && (after == null || minute.second > after ||
                (minute.second == after && minute.nano > start.afterNano)))
            val wanted = next == null && follows
            if (!wanted && !judgeAll) continue
            val replay = when (val judged = judge(view, bounds, minute, minutes.getValue(minute))) {
                is Judged.Refused -> return judged.result
                is Judged.Replayed -> judged.replay
            }
            if (!wanted) continue
            scanned++
            val revisions = replay.bars.filter { contained(bounds, it) }
            if (revisions.isNotEmpty()) {
                val (instrument, source) = series[index]
                items += MinuteRevisions(instrument, source, revisions.first().identity.startTime, frozenList(revisions))
            }
            if (items.size == limit || scanned >= limits.maxScannedPerPage) {
                next = HistoryCursor.Minutes(within.owner, query, index, minute.second, minute.nano)
            }
        }
        if (judgeAll) {
            unexplainedRevisions(view, bounds, minutes.keys)?.let { return it }
            within.memo?.judged?.add(query)
        }
        return page(items, next)
    }

    private sealed class Judged {
        class Replayed(val replay: MinuteReplay) : Judged()
        class Refused(val result: HistoryResult<Nothing>) : Judged()
    }

    /** Replays one pinned minute and proves that its stored chain still establishes that history. */
    private fun judge(view: MarketReadView, bounds: DatasetSnapshotSpec, minute: MinuteId, pinned: Int): Judged {
        val key = StoredMinuteKey(minute.series, minute.second, minute.nano)
        val receipts = when (val found = minuteEvidence(view, key, bounds)) {
            is Selected.Refused -> return Judged.Refused(found.result)
            is Selected.Receipts -> found.receipts
        }
        // The selection by series and minute must give exactly what the verified prefixes hold.
        if (receipts.size != pinned) {
            return Judged.Refused(scope.failure(IntegrityFinding(IntegrityReason.SQLITE_STRUCTURE)))
        }
        val replay = MinuteGroupVerifier.replay(receipts, bounds.availabilityCutoff)
        val log = FindingLog(limits.maxRetainedFindings)
        replay.findings.forEach(log::add)
        if (!replay.failed) {
            val first = receipts.first()
            val logical = LogicalBarIdentity(first.instrument, first.source, BarInterval.ONE_MINUTE, first.eventTime)
            val stored = view.revisions(StoredRevisionGroup(logical.fingerprint.hex, bounds.schemaVersion.value.toLong(),
                bounds.canonicalizationVersion.value.toLong()), MarketReadView.MAX_LINEAGE + 1)
            if (stored.size > MarketReadView.MAX_LINEAGE) {
                return Judged.Refused(HistoryResult.CapacityExceeded(HistoryCapacity.MINUTE_REVISIONS))
            }
            MinuteGroupVerifier.comparePinned(replay, stored, bounds.availabilityCutoff) { isPinned(bounds, it) }
                .forEach(log::add)
        }
        return if (log.total > 0) Judged.Refused(log.failure()) else Judged.Replayed(replay)
    }

    /**
     * A stored revision inside the bounds that no judged minute accounts for is tolerated only when it comes from
     * evidence outside the pinned scope.
     */
    private fun unexplainedRevisions(view: MarketReadView, bounds: DatasetSnapshotSpec,
        judged: Set<MinuteId>): HistoryResult<Nothing>? {
        var rows = 0
        for ((instrument, source) in seriesOf(bounds.scope)) {
            val series = StoredSeriesKey.of(instrument, source)
            var position: StoredRevisionPosition? = null
            do {
                val found = view.seriesRevisions(series, bounds.eventTimeRange, bounds.availabilityCutoff,
                    bounds.schemaVersion, bounds.canonicalizationVersion, position, CHUNK)
                for (row in found) {
                    val second = row.startSecond
                    val nano = row.startNano
                    val interval = row.intervalSeconds
                    val number = row.number
                    if (!row.readable || second == null || nano == null || interval == null || number == null) {
                        return scope.failure(IntegrityFinding(IntegrityReason.CORRUPT_REVISION))
                    }
                    if (++rows > limits.maxVerifiedRows) return HistoryResult.CapacityExceeded(HistoryCapacity.VERIFIED_ROWS)
                    val accounted = interval == BarInterval.ONE_MINUTE.seconds && MinuteId(series, second, nano) in judged
                    if (!accounted && row.lineage.all { isPinned(bounds, it) }) {
                        return scope.failure(IntegrityFinding(IntegrityReason.ORPHAN_REVISION,
                            revisionId = row.revisionId.takeIf(FINGERPRINT::matches),
                            instrumentFingerprint = instrument.fingerprint.hex))
                    }
                    position = StoredRevisionPosition(second, nano, interval, number, row.revisionId)
                }
            } while (found.size == CHUNK)
        }
        return null
    }

    private fun isPinned(bounds: DatasetSnapshotSpec, reference: StoredLineageRow): Boolean {
        val sequence = reference.sequence ?: return false
        return bounds.scope.highWater.any { it.session.value == reference.sessionId && sequence <= it.sequence.value }
    }

    private fun isPinned(bounds: DatasetSnapshotSpec, event: RawMarketEventEnvelope): Boolean =
        bounds.scope.highWater.any { it.session == event.ingestPosition.session && event.ingestPosition.sequence <= it.sequence }

    /**
     * Selects and verifies a snapshot inside one read transaction: the whole dataset structurally, then the committed
     * session set and high-water marks, the evidence inside the bounds, its replay, and agreement between that replay and
     * the stored revisions. Anything that cannot be verified yields no snapshot, within the V1 limits of [VerifiedScope].
     */
    fun capture(request: SnapshotRequest): HistoryResult<SnapshotHistory> = capture(request) { once(it) }

    private fun capture(request: SnapshotRequest,
        read: ((Boundary) -> HistoryResult<SnapshotHistory>) -> HistoryResult<SnapshotHistory>): HistoryResult<SnapshotHistory> {
        if (!supportedVersions(request.schemaVersion, request.parserVersion, request.canonicalizationVersion)) {
            return HistoryResult.Unavailable(HistoryUnavailableReason.UNSUPPORTED_VERSION)
        }
        val sources = request.sources.toSet()
        val wanted = request.instruments?.toSet()
        if (sources.isEmpty() || (wanted != null && (wanted.isEmpty() || !wanted.all { instrument ->
                sources.any { it.provider == instrument.provider && it.feed == instrument.feed }
            }))) return invalid()
        if (wanted != null && wanted.size > limits.maxInstruments) {
            return HistoryResult.CapacityExceeded(HistoryCapacity.INSTRUMENTS)
        }
        return read { captureWithin(it, request, sources, wanted) }
    }

    private fun captureWithin(within: Boundary, request: SnapshotRequest, sources: Set<MarketSourceIdentity>,
        wanted: Set<MarketInstrumentIdentity>?): HistoryResult<SnapshotHistory> {
        val view = within.view
        datasetProblem(within)?.let { return it }
        val included = ArrayList<SnapshotSession>()
        val others = ArrayList<SnapshotSession>()
        val empty = ArrayList<IngestSessionId>()
        var total = 0L
        var after: String? = null
        do {
            val rows = view.sessionPage(after, CHUNK)
            for (row in rows) {
                total++
                val stored = scope.storedSession(row) ?: return scope.badSession(row)
                after = row.sessionId
                val water = stored.highWater
                val requested = stored.source in sources
                if (water == null) {
                    if (requested) empty += stored.session
                } else {
                    (if (requested) included else others) += SnapshotSession(stored.session, stored.source, water)
                }
                if (included.size + empty.size > limits.maxSessions) {
                    return HistoryResult.CapacityExceeded(HistoryCapacity.SESSIONS)
                }
            }
        } while (rows.size == CHUNK)
        if (included.isEmpty()) {
            return HistoryResult.Unavailable(if (total == 0L) HistoryUnavailableReason.EMPTY_DATASET
                else HistoryUnavailableReason.NO_COMMITTED_EVIDENCE)
        }
        included.sortBy { it.session.value }
        val range = request.eventTimeRange
        val cutoff = request.availabilityCutoff
        val selected = when (val found = verifyAndSelect(view, included, others, range, cutoff,
            { wanted == null || it.instrument in wanted },
            { it.schemaVersion == request.schemaVersion && it.parserVersion == request.parserVersion })) {
            is Selected.Refused -> return found.result
            is Selected.Receipts -> found.receipts
        }
        if (selected.isEmpty()) return HistoryResult.Unavailable(HistoryUnavailableReason.NO_MATCHING_EVIDENCE)
        // The whole dataset was verified, so a conflicting identity is searched for wherever it is stored.
        val positions = selected.mapTo(HashSet()) { it.ingestPosition }
        scope.providerConflicts(view, cutoff, { true }, { it.ingestPosition in positions })?.let { return it }
        val instruments = wanted ?: selected.map { it.instrument }.toSet()
        if (instruments.size > limits.maxInstruments) return HistoryResult.CapacityExceeded(HistoryCapacity.INSTRUMENTS)
        if (selected.map { DatasetSourcePolicy.isCandidate(it.instrument, it.source) }.distinct().size > 1) {
            return HistoryResult.Unavailable(HistoryUnavailableReason.MIXED_SOURCE_ELIGIBILITY)
        }
        val spec = DatasetSnapshotSpec(reader.datasetId, request.schemaVersion, request.parserVersion,
            request.canonicalizationVersion, request.qualityPolicyVersion,
            DatasetSnapshotScope(sources, instruments, included.map { IngestPosition(it.session, it.highWater) }), range, cutoff)

        val log = FindingLog(limits.maxRetainedFindings)
        val replays = LinkedHashMap<MinuteId, MinuteReplay>()
        for ((minute, receipts) in minutesOf(selected)) {
            if (receipts.size > limits.maxMinuteEvidence) return HistoryResult.CapacityExceeded(HistoryCapacity.MINUTE_EVIDENCE)
            val replay = MinuteGroupVerifier.replay(receipts, cutoff)
            replay.findings.forEach(log::add)
            replays[minute] = replay
        }
        compareStored(view, spec, replays, log)?.let { return it }
        if (log.total > 0) return log.failure()
        val bars = replays.values.flatMap { it.bars }.filter { contained(spec, it) }
        val attested = view.attestation
        val anchor = attested?.let { trust ->
            SnapshotAnchor(trust.generation, trust.headAt(trust.generation)
                ?: return scope.failure(IntegrityFinding(IntegrityReason.TRUSTED_EVIDENCE_ALTERED)))
        }
        val snapshot = MarketSnapshot(spec, view.schemaFingerprint, included, empty, selected.size,
            rawEvidenceDigest(reader.datasetId, selected), bars.size, canonicalResultDigest(spec, bars), anchor)
        return HistoryResult.Complete(SnapshotHistory(snapshot, selected, bars, attested?.nativeEvidence != false,
            anchor?.let { 0L }))
    }

    /** Every stored revision inside the bounds must be the replayed one, and every replayed one must be stored. */
    private fun compareStored(view: MarketReadView, spec: DatasetSnapshotSpec, replays: Map<MinuteId, MinuteReplay>,
        log: FindingLog): HistoryResult<Nothing>? {
        val compared = HashSet<MinuteId>()
        for ((instrument, source) in seriesOf(spec.scope)) {
            val series = StoredSeriesKey.of(instrument, source)
            val chain = ArrayList<StoredRevisionRow>()
            fun judge() {
                val first = chain.firstOrNull() ?: return
                val minute = MinuteId(series, first.startSecond ?: 0L, first.startNano ?: 0L)
                val oneMinute = first.intervalSeconds == BarInterval.ONE_MINUTE.seconds
                val replay = if (oneMinute) replays[minute] else null
                if (replay != null) {
                    compared += minute
                    MinuteGroupVerifier.compare(replay, chain).forEach(log::add)
                } else {
                    val reason = if (oneMinute) IntegrityReason.ORPHAN_REVISION else IntegrityReason.UNSUPPORTED_REVISION
                    chain.forEach {
                        log.add(IntegrityFinding(reason, revisionId = it.revisionId.takeIf(FINGERPRINT::matches),
                            instrumentFingerprint = instrument.fingerprint.hex))
                    }
                }
                chain.clear()
            }
            var position: StoredRevisionPosition? = null
            do {
                val rows = view.seriesRevisions(series, spec.eventTimeRange, spec.availabilityCutoff, spec.schemaVersion,
                    spec.canonicalizationVersion, position, CHUNK)
                for (row in rows) {
                    val second = row.startSecond
                    val nano = row.startNano
                    val interval = row.intervalSeconds
                    val number = row.number
                    // A row that cannot be read exactly cannot position the next page.
                    if (!row.readable || second == null || nano == null || interval == null || number == null) {
                        return scope.failure(IntegrityFinding(IntegrityReason.CORRUPT_REVISION))
                    }
                    val head = chain.firstOrNull()
                    if (head != null && (head.startSecond != second || head.startNano != nano || head.intervalSeconds != interval)) judge()
                    chain += row
                    if (chain.size > MarketReadView.MAX_LINEAGE) return HistoryResult.CapacityExceeded(HistoryCapacity.MINUTE_REVISIONS)
                    position = StoredRevisionPosition(second, nano, interval, number, row.revisionId)
                }
            } while (rows.size == CHUNK)
            judge()
        }
        replays.filterKeys { it !in compared }.values.forEach { replay ->
            MinuteGroupVerifier.compare(replay, emptyList()).forEach(log::add)
        }
        return null
    }

    /**
     * Rebuilds a captured snapshot from its pinned sessions only and proves both digests. Receipts, sessions and
     * revisions added after capture cannot change the result. Stored revisions are not consulted.
     */
    fun load(snapshot: MarketSnapshot): HistoryResult<SnapshotHistory> = once { load(it, snapshot) }

    private fun load(within: Boundary, snapshot: MarketSnapshot): HistoryResult<SnapshotHistory> {
        within.memo?.loaded?.get(snapshot.manifestFingerprint)?.let { return HistoryResult.Complete(it) }
        val view = within.view
        val spec = snapshot.spec
        fun invalidSnapshot(reason: SnapshotInvalidReason) = HistoryResult.InvalidSnapshot(reason)
        if (spec.datasetId != reader.datasetId) return invalidSnapshot(SnapshotInvalidReason.WRONG_DATASET)
        if (snapshot.schemaFingerprint != view.schemaFingerprint) return invalidSnapshot(SnapshotInvalidReason.SCHEMA_CHANGED)
        val attested = view.attestation
        val anchor = snapshot.anchor
        // A snapshot of a trusted dataset belongs only to a history that still holds the state it was captured from.
        if (attested != null && (anchor == null || attested.headAt(anchor.generation) != anchor.head)) {
            return invalidSnapshot(SnapshotInvalidReason.TRUSTED_LINEAGE_MISMATCH)
        }
        if (spec.scope.highWater != snapshot.sessions.map { IngestPosition(it.session, it.highWater) }) {
            return invalidSnapshot(SnapshotInvalidReason.MANIFEST_INCONSISTENT)
        }
        boundsProblem(view, spec)?.let { return it }
        if (snapshot.sessions.any { view.session(it.session.value)?.source != it.source }) {
            return invalidSnapshot(SnapshotInvalidReason.MANIFEST_INCONSISTENT)
        }
        val selected = when (val found = select(view, snapshot.sessions, spec.eventTimeRange, spec.availabilityCutoff,
            { inBounds(spec, it) }, { versioned(spec, it) })) {
            is Selected.Refused -> return found.result
            is Selected.Receipts -> found.receipts
        }
        if (selected.size != snapshot.receiptCount || rawEvidenceDigest(reader.datasetId, selected) != snapshot.rawEvidenceDigest) {
            return invalidSnapshot(SnapshotInvalidReason.RAW_EVIDENCE_MISMATCH)
        }
        val positions = selected.mapTo(HashSet()) { it.ingestPosition }
        scope.providerConflicts(view, spec.availabilityCutoff, { isPinned(spec, it) }, { it.ingestPosition in positions })
            ?.let { return it }
        val bars = ArrayList<CanonicalMarketBar>()
        for ((_, receipts) in minutesOf(selected)) {
            if (receipts.size > limits.maxMinuteEvidence) {
                return HistoryResult.CapacityExceeded(HistoryCapacity.MINUTE_EVIDENCE)
            }
            val replay = MinuteGroupVerifier.replay(receipts, spec.availabilityCutoff)
            if (replay.failed) return invalidSnapshot(SnapshotInvalidReason.CANONICAL_MISMATCH)
            bars += replay.bars.filter { contained(spec, it) }
        }
        if (bars.size != snapshot.barCount || canonicalResultDigest(spec, bars) != snapshot.canonicalDigest) {
            return invalidSnapshot(SnapshotInvalidReason.CANONICAL_MISMATCH)
        }
        val appended = if (attested == null || anchor == null) null else attested.generation - anchor.generation
        val history = SnapshotHistory(snapshot, selected, bars, attested?.nativeEvidence != false, appended)
        within.memo?.loaded?.put(snapshot.manifestFingerprint, history)
        return HistoryResult.Complete(history)
    }

    /**
     * Pages of the raw receipts of a snapshot, from its verified content: unlike [receipts], a receipt whose content or
     * times changed since capture refuses the read. [ReadGuarantee.VERIFIED_SNAPSHOT].
     */
    fun verifiedReceipts(snapshot: MarketSnapshot, cursor: HistoryCursor? = null,
        limit: Int = limits.maxPageSize): HistoryResult<HistoryPage<RawMarketEventEnvelope>> =
        once { verifiedReceipts(it, snapshot, cursor, limit) }

    private fun verifiedReceipts(within: Boundary, snapshot: MarketSnapshot, cursor: HistoryCursor?,
        limit: Int): HistoryResult<HistoryPage<RawMarketEventEnvelope>> {
        if (!validPage(limit)) return invalid()
        return when (val loaded = load(within, snapshot)) {
            is HistoryResult.Complete -> loaded.value.evidenceAsOf(snapshot.spec.availabilityCutoff, cursor, limit)
            is HistoryResult.IntegrityFailure -> loaded
            is HistoryResult.InvalidSnapshot -> loaded
            is HistoryResult.CapacityExceeded -> loaded
            is HistoryResult.Unavailable -> loaded
            is HistoryResult.Partial -> invalid()
        }
    }

    private sealed class Selected {
        class Receipts(val receipts: List<RawMarketEventEnvelope>) : Selected()
        class Refused(val result: HistoryResult<Nothing>) : Selected()
    }

    /**
     * Capture selection. Reads every committed receipt of every stored session, so a damaged one cannot fall outside
     * the bounds unnoticed, and selects those of the requested sessions that are inside them.
     */
    private fun verifyAndSelect(view: MarketReadView, requested: List<SnapshotSession>, others: List<SnapshotSession>,
        range: MarketTimeRange, cutoff: MarketTimestamp, wanted: (RawMarketEventEnvelope) -> Boolean,
        versionMatches: (RawMarketEventEnvelope) -> Boolean): Selected {
        val selected = ArrayList<RawMarketEventEnvelope>()
        for ((session, isRequested) in requested.map { it to true } + others.map { it to false }) {
            var after = -1L
            do {
                val rows = view.prefixReceipts(session.session.value, after, session.highWater.value, CHUNK)
                for (row in rows) {
                    val event = row.event ?: return Selected.Refused(scope.corrupt(row))
                    after = event.ingestPosition.sequence.value
                    if (event.source != session.source) {
                        return Selected.Refused(scope.failure(MinuteGroupVerifier.finding(IntegrityReason.SOURCE_MISMATCH, event)))
                    }
                    if (!isRequested || event.eventTime !in range ||
                        !MarketAvailability.isVisible(event.availableAt, cutoff) || !wanted(event)) continue
                    if (!versionMatches(event)) return Selected.Refused(unsupportedVersion(event))
                    if (selected.size >= limits.maxSnapshotReceipts) {
                        return Selected.Refused(HistoryResult.CapacityExceeded(HistoryCapacity.SNAPSHOT_RECEIPTS))
                    }
                    selected += event
                }
            } while (rows.size == CHUNK)
        }
        return Selected.Receipts(selected)
    }

    /** Visits only the given session prefixes, one bounded page at a time, in manifest order. */
    private fun select(view: MarketReadView, sessions: List<SnapshotSession>, range: MarketTimeRange, cutoff: MarketTimestamp,
        wanted: (RawMarketEventEnvelope) -> Boolean, versionMatches: (RawMarketEventEnvelope) -> Boolean): Selected {
        val selected = ArrayList<RawMarketEventEnvelope>()
        for (session in sessions) {
            var after = -1L
            do {
                val rows = view.sessionReceipts(session.session.value, after, session.highWater.value, range, cutoff, CHUNK)
                for (row in rows) {
                    val event = row.event ?: return Selected.Refused(scope.corrupt(row))
                    after = event.ingestPosition.sequence.value
                    if (event.source != session.source) {
                        return Selected.Refused(scope.failure(MinuteGroupVerifier.finding(IntegrityReason.SOURCE_MISMATCH, event)))
                    }
                    if (!wanted(event)) continue
                    if (!versionMatches(event)) return Selected.Refused(unsupportedVersion(event))
                    if (selected.size >= limits.maxSnapshotReceipts) {
                        return Selected.Refused(HistoryResult.CapacityExceeded(HistoryCapacity.SNAPSHOT_RECEIPTS))
                    }
                    selected += event
                }
            } while (rows.size == CHUNK)
        }
        return Selected.Receipts(selected)
    }

    private fun minuteEvidence(view: MarketReadView, key: StoredMinuteKey, bounds: DatasetSnapshotSpec): Selected {
        val selected = ArrayList<RawMarketEventEnvelope>()
        var after: StoredReceiptPosition? = null
        do {
            val rows = view.minuteReceipts(key, after, CHUNK)
            for (row in rows) {
                val event = row.event ?: return Selected.Refused(scope.corrupt(row))
                after = StoredReceiptPosition(row.sessionId, event.ingestPosition.sequence.value)
                if (!inBounds(bounds, event)) continue
                if (!versioned(bounds, event)) return Selected.Refused(unsupportedVersion(event))
                if (selected.size >= limits.maxMinuteEvidence) {
                    return Selected.Refused(HistoryResult.CapacityExceeded(HistoryCapacity.MINUTE_EVIDENCE))
                }
                selected += event
            }
        } while (rows.size == CHUNK)
        return Selected.Receipts(selected)
    }

    private fun boundsProblem(view: MarketReadView, bounds: DatasetSnapshotSpec): HistoryResult<Nothing>? {
        fun invalidBounds(reason: SnapshotInvalidReason) = HistoryResult.InvalidSnapshot(reason)
        if (bounds.datasetId != reader.datasetId) return invalidBounds(SnapshotInvalidReason.WRONG_DATASET)
        if (!supportedVersions(bounds.schemaVersion, bounds.parserVersion, bounds.canonicalizationVersion)) {
            return invalidBounds(SnapshotInvalidReason.UNSUPPORTED_VERSION)
        }
        if (bounds.scope.highWater.size > limits.maxSessions) return HistoryResult.CapacityExceeded(HistoryCapacity.SESSIONS)
        if (bounds.scope.instruments.size > limits.maxInstruments) {
            return HistoryResult.CapacityExceeded(HistoryCapacity.INSTRUMENTS)
        }
        for (position in bounds.scope.highWater) {
            val row = view.session(position.session.value) ?: return invalidBounds(SnapshotInvalidReason.SESSION_PREFIX_MISSING)
            val source = row.source
            if (source == null || source !in bounds.scope.sources) return invalidBounds(SnapshotInvalidReason.MANIFEST_INCONSISTENT)
            val stored = row.highWater
            val through = position.sequence.value
            if (stored == null || stored < through || !view.prefix(row.sessionId, through).intact(through)) {
                return invalidBounds(SnapshotInvalidReason.SESSION_PREFIX_MISSING)
            }
        }
        return null
    }

    private fun <T> reading(block: (MarketReadView) -> HistoryResult<T>): HistoryResult<T> =
        when (val read = reader.read(block)) {
            is MarketRead.Success -> read.value
            is MarketRead.Failed -> unreadable(read)
        }

    private fun validPage(limit: Int) = limit in 1..limits.maxPageSize
    private fun invalid() = HistoryResult.Unavailable(HistoryUnavailableReason.INVALID_REQUEST)
    private fun <T> page(items: List<T>, next: HistoryCursor?): HistoryResult<HistoryPage<T>> =
        if (next == null) HistoryResult.Complete(HistoryPage(items)) else HistoryResult.Partial(HistoryPage(items), next)

    private fun unsupportedVersion(event: RawMarketEventEnvelope) =
        scope.failure(MinuteGroupVerifier.finding(IntegrityReason.UNSUPPORTED_VERSION, event))

    private companion object {
        const val CHUNK = 256
        val FINGERPRINT = Regex("[0-9a-f]{64}")
    }
}

/** One logical minute inside a series. */
internal data class MinuteId(val series: StoredSeriesKey, val second: Long, val nano: Long)

internal fun minuteOf(event: RawMarketEventEnvelope) = MinuteId(StoredSeriesKey.of(event.instrument, event.source),
    event.eventTime.epochSecond, event.eventTime.nanoAdjustment.toLong())

/** Bar evidence grouped by minute, in a deterministic order. */
internal fun minutesOf(receipts: List<RawMarketEventEnvelope>): Map<MinuteId, List<RawMarketEventEnvelope>> {
    val groups = receipts.filter { it.payload is RawMarketPayload.Bar }.groupBy(::minuteOf)
    val ordered = LinkedHashMap<MinuteId, List<RawMarketEventEnvelope>>()
    groups.keys.sortedWith(compareBy({ it.series.toString() }, { it.second }, { it.nano })).forEach { ordered[it] = groups.getValue(it) }
    return ordered
}

/** Compatible instrument and source pairs of a scope, in the scope's canonical order. */
internal fun seriesOf(scope: DatasetSnapshotScope): List<Pair<MarketInstrumentIdentity, MarketSourceIdentity>> =
    scope.instruments.flatMap { instrument ->
        scope.sources.filter { it.provider == instrument.provider && it.feed == instrument.feed }.map { instrument to it }
    }

internal fun supportedVersions(schema: DatasetSchemaVersion, parser: ParserVersion, canonical: CanonicalizationVersion) =
    schema.value == 1 && parser.value == 1 && canonical.value == 1

/** Raw membership: source, instrument, session high-water, half open event range and inclusive availability cutoff. */
internal fun inBounds(spec: DatasetSnapshotSpec, event: RawMarketEventEnvelope): Boolean =
    spec.scope.contains(event.instrument, event.source, event.ingestPosition) && event.eventTime in spec.eventTimeRange &&
        MarketAvailability.isVisible(event.availableAt, spec.availabilityCutoff)

internal fun versioned(spec: DatasetSnapshotSpec, event: RawMarketEventEnvelope): Boolean =
    event.schemaVersion == spec.schemaVersion && event.parserVersion == spec.parserVersion

/** A bar belongs to a result only when its whole interval is inside the event range. */
internal fun contained(spec: DatasetSnapshotSpec, bar: CanonicalMarketBar): Boolean =
    bar.identity.startTime in spec.eventTimeRange && bar.endTime <= spec.eventTimeRange.endExclusive
