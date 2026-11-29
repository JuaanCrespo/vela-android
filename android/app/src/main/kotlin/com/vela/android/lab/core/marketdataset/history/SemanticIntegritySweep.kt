package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.util.Collections
import java.util.WeakHashMap

enum class SweepPhase { STRUCTURE, SESSIONS, RECEIPTS, MINUTES, REVISIONS, DONE }

/** Only CLEAN is a pass. Neither it nor any other status says the provider data is complete. */
enum class SweepStatus {
    IN_PROGRESS,
    /** Everything inside the boundary was judged and nothing was found. */
    CLEAN,
    /** There is no receipt and no revision: nothing was judged. */
    EMPTY,
    /** Everything was judged and problems were found. */
    FINDINGS,
    /** The traversal ended but some part could not be judged. */
    INCOMPLETE,
    /** The dataset changed while sweeping. Start again. */
    BOUNDARY_CHANGED,
}

data class SweepProgress(val sessions: Long = 0, val receipts: Long = 0, val minutes: Long = 0, val revisionChains: Long = 0)

/** Each value names the last row traversed in its phase. */
internal data class SweepCursor(val session: Long? = null, val receipt: Long? = null, val minute: Long? = null,
    val chain: Long? = null)

/**
 * Immutable position of a sweep over one dataset. Only the sweep that issued it can continue it. scanned identifies
 * the state of the dataset, as the sweep's own connection sees it, that every step must judge.
 */
class SweepState internal constructor(
    val datasetId: DatasetId,
    internal val scanned: StoredBoundary,
    val phase: SweepPhase,
    internal val cursor: SweepCursor,
    val progress: SweepProgress,
    findings: List<IntegrityFinding>,
    val totalFindings: Long,
    /** Parts that could not be judged: sessions, minutes or revision chains, and unreadable rows. */
    val unverified: Long,
    val status: SweepStatus,
) {
    /** The row counts of the swept state. */
    val boundary: MarketTableCounts get() = scanned.counts
    /** At most the configured number; totalFindings stays exact. */
    val findings: List<IntegrityFinding> = frozenList(findings)
    val findingsTruncated: Boolean get() = totalFindings > findings.size
    val passed: Boolean get() = status == SweepStatus.CLEAN
}

/**
 * Read-only semantic verification of a whole dataset, one bounded step at a time. It judges what SQLite's own checks
 * cannot: whether the stored evidence replays, and whether the stored revisions are exactly that replay. Nothing is
 * repaired, deleted or rewritten.
 *
 * Tables are append only, so unchanged row counts and an unchanged data version prove that every step saw the same
 * rows. A step that finds otherwise stops the sweep as BOUNDARY_CHANGED; the dataset must be quiet while it is swept.
 * A sweep lives in memory: it cannot be resumed by another instance, reader or process.
 *
 * V1 scope of every verdict: stored structure and meaning, not authenticity. The times of a receipt that no revision
 * cites, and the existence of a session whose every row was deleted, are protected by nothing V1 stores.
 */
class SemanticIntegritySweep(private val reader: MarketDatasetReader, private val limits: HistoryLimits = HistoryLimits(),
    private val unitsPerStep: Int = 256) {
    init { require(unitsPerStep in 1..MAX_UNITS) }

    /** The states this sweep produced, compared by identity and held only while the caller holds them. */
    private val issued: MutableSet<SweepState> = Collections.newSetFromMap(WeakHashMap())

    fun start(): HistoryResult<SweepState> = reading { view ->
        HistoryResult.Complete(issue(SweepState(reader.datasetId, view.boundary(), SweepPhase.STRUCTURE, SweepCursor(),
            SweepProgress(), emptyList(), 0, 0, SweepStatus.IN_PROGRESS)))
    }

    /**
     * Processes at most unitsPerStep units of one phase inside one read transaction. A finished state is returned as
     * is. A state of any other sweep is refused, finished or not.
     */
    fun step(state: SweepState): HistoryResult<SweepState> {
        if (!synchronized(issued) { state in issued }) {
            return HistoryResult.Unavailable(HistoryUnavailableReason.INVALID_REQUEST)
        }
        if (state.status != SweepStatus.IN_PROGRESS) return HistoryResult.Complete(state)
        return reading { view ->
            val work = Work(state, limits.maxRetainedFindings)
            if (view.boundary() != state.scanned) {
                return@reading HistoryResult.Complete(issue(work.result(state.phase, SweepStatus.BOUNDARY_CHANGED)))
            }
            val next = when (state.phase) {
                SweepPhase.STRUCTURE -> structure(view, work)
                SweepPhase.SESSIONS -> sessions(view, work)
                SweepPhase.RECEIPTS -> receipts(view, work)
                SweepPhase.MINUTES -> minutes(view, work)
                SweepPhase.REVISIONS -> revisionChains(view, work)
                SweepPhase.DONE -> SweepPhase.DONE
            }
            HistoryResult.Complete(issue(work.result(next, if (next != SweepPhase.DONE) SweepStatus.IN_PROGRESS else when {
                work.unverified > 0 -> SweepStatus.INCOMPLETE
                work.total > 0 -> SweepStatus.FINDINGS
                state.boundary.receipts == 0L && state.boundary.revisions == 0L -> SweepStatus.EMPTY
                else -> SweepStatus.CLEAN
            })))
        }
    }

    private fun issue(state: SweepState): SweepState = state.also { synchronized(issued) { issued.add(it) } }

    /** Runs until finished or until maxSteps. A state still IN_PROGRESS is not a pass. */
    fun run(maxSteps: Int): HistoryResult<SweepState> {
        require(maxSteps >= 0)
        var current = start()
        repeat(maxSteps) {
            val state = (current as? HistoryResult.Complete)?.value ?: return current
            if (state.status != SweepStatus.IN_PROGRESS) return current
            current = step(state)
        }
        return current
    }

    /** Accumulates one step. Retention is bounded; the total stays exact. */
    private class Work(private val from: SweepState, private val retention: Int) {
        private val findings = from.findings.toMutableList()
        var total = from.totalFindings
            private set
        var unverified = from.unverified
        var cursor = from.cursor
        var progress = from.progress
        fun add(finding: IntegrityFinding) { total++; if (findings.size < retention) findings += finding }
        fun result(phase: SweepPhase, status: SweepStatus) = SweepState(from.datasetId, from.scanned, phase, cursor,
            progress, findings, total, unverified, status)
    }

    private fun structure(view: MarketReadView, work: Work): SweepPhase {
        val (integrity, foreignKeys) = view.structuralProblems(STRUCTURE_CAP)
        repeat(integrity) { work.add(IntegrityFinding(IntegrityReason.SQLITE_STRUCTURE)) }
        repeat(foreignKeys) { work.add(IntegrityFinding(IntegrityReason.FOREIGN_KEY)) }
        // A value of the wrong storage class may be invisible to every later lookup, so the sweep cannot be complete.
        var mistyped = 0
        for ((table, amount) in view.mistypedRows(STRUCTURE_CAP)) {
            repeat(amount) { work.add(IntegrityFinding(mistypedReason(table))) }
            mistyped += amount
        }
        if (integrity + foreignKeys + mistyped > 0) work.unverified++
        return SweepPhase.SESSIONS
    }

    private fun mistypedReason(table: String) = when (table) {
        "ingest_sessions", "session_high_water" -> IntegrityReason.SESSION_IDENTITY
        "raw_receipts" -> IntegrityReason.CORRUPT_RECEIPT
        "bar_lineage" -> IntegrityReason.LINEAGE_MISMATCH
        else -> IntegrityReason.CORRUPT_REVISION
    }

    private fun validSessionId(value: String): Boolean = try {
        IngestSessionId(value); true
    } catch (_: DatasetValidationException) { false }

    private fun sessions(view: MarketReadView, work: Work): SweepPhase {
        val rows = view.sessionScan(work.cursor.session, unitsPerStep)
        for (scanned in rows) {
            val row = scanned.item
            work.cursor = work.cursor.copy(session = scanned.anchor)
            work.progress = work.progress.copy(sessions = work.progress.sessions + 1)
            val id = row.sessionId.takeIf { it.isNotEmpty() && it.length <= MAX_REPORTED_ID }
            if (row.source == null || !row.textIdentity || !validSessionId(row.sessionId)) {
                work.add(IntegrityFinding(IntegrityReason.SESSION_IDENTITY, id)); work.unverified++
            }
            // An identifier that does not read back exactly addresses nothing: its prefix cannot be judged.
            if (!row.textIdentity) continue
            val prefix = view.prefix(row.sessionId, Long.MAX_VALUE)
            val water = row.highWater
            if (!row.recorded || !row.readableHighWater || prefix.mistyped ||
                (if (water == null) prefix.count != 0L else !prefix.intact(water))) {
                work.add(IntegrityFinding(IntegrityReason.SESSION_PREFIX, id)); work.unverified++
            }
        }
        return if (rows.size < unitsPerStep) SweepPhase.RECEIPTS else SweepPhase.SESSIONS
    }

    private fun receipts(view: MarketReadView, work: Work): SweepPhase {
        val rows = view.receiptScan(work.cursor.receipt, unitsPerStep)
        for (scanned in rows) {
            val row = scanned.item
            val sequence = row.sequence
            work.cursor = work.cursor.copy(receipt = scanned.anchor)
            work.progress = work.progress.copy(receipts = work.progress.receipts + 1)
            val event = row.event
            if (event == null || sequence == null) {
                work.add(IntegrityFinding(IntegrityReason.CORRUPT_RECEIPT,
                    row.sessionId.takeIf { it.isNotEmpty() && it.length <= MAX_REPORTED_ID }, sequence,
                    contentFingerprint = row.contentFingerprint))
                work.unverified++
                continue
            }
            fun finding(reason: IntegrityReason) = MinuteGroupVerifier.finding(reason, event)
            if (view.session(row.sessionId)?.source != event.source) work.add(finding(IntegrityReason.SOURCE_MISMATCH))
            if (!supportedEvidence(event)) { work.add(finding(IntegrityReason.UNSUPPORTED_VERSION)); work.unverified++ }
            if (event.providerEventId != null &&
                view.providerIdentityConflict(event.eventIdentity.fingerprint, event.contentFingerprint)) {
                work.add(finding(IntegrityReason.PROVIDER_ID_CONFLICT))
            }
        }
        return if (rows.size < unitsPerStep) SweepPhase.MINUTES else SweepPhase.RECEIPTS
    }

    private fun minutes(view: MarketReadView, work: Work): SweepPhase {
        val units = minOf(unitsPerStep, MarketReadView.MAX_ROWS_PER_QUERY)
        val keys = view.minuteScan(work.cursor.minute, units)
        for (scanned in keys) {
            work.cursor = work.cursor.copy(minute = scanned.anchor)
            work.progress = work.progress.copy(minutes = work.progress.minutes + 1)
            val key = scanned.item
            if (key == null) unjudged(work, IntegrityReason.CORRUPT_RECEIPT) else judgeMinute(view, key, work)
        }
        return if (keys.size < units) SweepPhase.REVISIONS else SweepPhase.MINUTES
    }

    /** A stored group that could not be judged: reported and unverified, never passed over. */
    private fun unjudged(work: Work, reason: IntegrityReason) {
        work.add(IntegrityFinding(reason))
        work.unverified++
    }

    private fun judgeMinute(view: MarketReadView, key: StoredMinuteKey, work: Work) {
        val evidence = ArrayList<RawMarketEventEnvelope>()
        var after: StoredReceiptPosition? = null
        do {
            val rows = view.minuteReceipts(key, after, CHUNK)
            for (row in rows) {
                // Unreadable and unsupported rows were already reported; their minute cannot be judged.
                val event = row.event
                if (event == null || !supportedEvidence(event)) { work.unverified++; return }
                after = StoredReceiptPosition(row.sessionId, event.ingestPosition.sequence.value)
                if (evidence.size >= limits.maxMinuteEvidence) {
                    work.add(MinuteGroupVerifier.finding(IntegrityReason.EVIDENCE_CAPACITY, event))
                    work.unverified++
                    return
                }
                evidence += event
            }
        } while (rows.size == CHUNK)
        if (evidence.isEmpty()) { unjudged(work, IntegrityReason.CORRUPT_RECEIPT); return }
        val replay = MinuteGroupVerifier.replay(evidence, evidence.maxOf { it.availableAt })
        replay.findings.forEach(work::add)
        if (replay.findings.any { it.reason.category == IntegrityCategory.UNVERIFIED }) { work.unverified++; return }
        val first = evidence.first()
        if (!BarInterval.ONE_MINUTE.isBoundary(first.eventTime)) return
        val logical = LogicalBarIdentity(first.instrument, first.source, BarInterval.ONE_MINUTE, first.eventTime)
        val stored = view.revisions(StoredRevisionGroup(logical.fingerprint.hex, 1, 1), MarketReadView.MAX_LINEAGE + 1)
        if (stored.size > MarketReadView.MAX_LINEAGE) {
            work.add(MinuteGroupVerifier.finding(IntegrityReason.EVIDENCE_CAPACITY, first))
            work.unverified++
            return
        }
        val compared = MinuteGroupVerifier.compare(replay, stored)
        compared.forEach(work::add)
        if (compared.any { it.reason.category == IntegrityCategory.UNVERIFIED }) work.unverified++
    }

    /** Catches stored chains that the evidence driven phase cannot reach. */
    private fun revisionChains(view: MarketReadView, work: Work): SweepPhase {
        val groups = view.revisionScan(work.cursor.chain, unitsPerStep)
        for (scanned in groups) {
            work.cursor = work.cursor.copy(chain = scanned.anchor)
            work.progress = work.progress.copy(revisionChains = work.progress.revisionChains + 1)
            val group = scanned.item
            val row = group?.let { view.revisions(it, 1).firstOrNull() }
            if (group == null || row == null) { unjudged(work, IntegrityReason.CORRUPT_REVISION); continue }
            fun report(reason: IntegrityReason) = work.add(IntegrityFinding(reason,
                revisionId = row.revisionId.takeIf(FINGERPRINT::matches),
                instrumentFingerprint = row.series.identity()?.first?.fingerprint?.hex))
            if (group.schemaVersion != 1L || group.canonicalVersion != 1L) {
                report(IntegrityReason.UNSUPPORTED_VERSION); work.unverified++; continue
            }
            val identity = row.series.identity()
            val second = row.startSecond
            val logical = if (identity == null || second == null || row.startNano != 0L) null else try {
                LogicalBarIdentity(identity.first, identity.second, BarInterval.ONE_MINUTE, MarketTimestamp(second, 0))
            } catch (_: DatasetValidationException) { null }
            if (row.intervalSeconds != BarInterval.ONE_MINUTE.seconds) report(IntegrityReason.UNSUPPORTED_REVISION)
            else if (logical == null || logical.fingerprint.hex != group.logicalId) report(IntegrityReason.CORRUPT_REVISION)
            else if (!view.barEvidenceExists(StoredMinuteKey(row.series, logical.startTime.epochSecond, 0L))) {
                report(IntegrityReason.ORPHAN_REVISION)
            }
        }
        return if (groups.size < unitsPerStep) SweepPhase.DONE else SweepPhase.REVISIONS
    }

    private fun supportedEvidence(event: RawMarketEventEnvelope) =
        event.schemaVersion.value == 1 && event.parserVersion.value == 1

    private fun reading(block: (MarketReadView) -> HistoryResult<SweepState>): HistoryResult<SweepState> =
        when (val read = reader.read(block)) {
            is MarketRead.Success -> read.value
            is MarketRead.Failed -> HistoryResult.Unavailable(when (read.reason) {
                MarketReaderFailure.MISSING -> HistoryUnavailableReason.DATASET_MISSING
                MarketReaderFailure.BUSY -> HistoryUnavailableReason.DATASET_BUSY
                MarketReaderFailure.CLOSED -> HistoryUnavailableReason.DATASET_CLOSED
                MarketReaderFailure.UNSUPPORTED_SCHEMA, MarketReaderFailure.INCOMPATIBLE_SCHEMA,
                MarketReaderFailure.WRONG_DATASET -> HistoryUnavailableReason.DATASET_INCOMPATIBLE
                MarketReaderFailure.FAILURE -> HistoryUnavailableReason.DATASET_FAILURE
            })
        }

    private companion object {
        const val MAX_UNITS = 1_000
        const val CHUNK = 256
        const val STRUCTURE_CAP = 16
        const val MAX_REPORTED_ID = 128
        val FINGERPRINT = Regex("[0-9a-f]{64}")
    }
}
