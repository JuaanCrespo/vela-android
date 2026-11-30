package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.MarketRead
import com.vela.android.lab.core.marketdataset.storage.MarketReaderFailure
import com.vela.android.lab.core.marketdataset.storage.MarketTrustFailure
import com.vela.android.lab.core.marketdataset.storage.StoredBoundary
import com.vela.android.lab.core.marketdataset.storage.StoredSeriesKey

/**
 * Capacities of offline reads. Configuration may lower them, never raise them. A request that does not fit is
 * reported as CapacityExceeded or as an unverified part: nothing is silently dropped.
 */
data class HistoryLimits(
    val maxSessions: Int = 1_024,
    val maxInstruments: Int = 64,
    val maxSnapshotReceipts: Int = 20_000,
    val maxMinuteEvidence: Int = 512,
    val maxPageSize: Int = 500,
    val maxScannedPerPage: Int = 2_048,
    val maxRetainedFindings: Int = 200,
    /**
     * Stored rows one read verifies before it answers: every evidence row of the dataset, or every receipt of the pinned
     * prefixes. A larger scope is not verified and therefore not answered.
     */
    val maxVerifiedRows: Int = 200_000,
) {
    init {
        require(maxSessions in 1..1_024 && maxInstruments in 1..64 && maxSnapshotReceipts in 1..20_000 &&
            maxMinuteEvidence in 1..512 && maxPageSize in 1..500 && maxScannedPerPage in 1..2_048 &&
            maxRetainedFindings in 1..200 && maxVerifiedRows in 1..200_000)
    }
}

/** VERIFIED_ROWS: the scope is too large to verify, so nothing is known about it. */
enum class HistoryCapacity { SESSIONS, INSTRUMENTS, SNAPSHOT_RECEIPTS, MINUTE_EVIDENCE, MINUTE_REVISIONS, VERIFIED_ROWS }

enum class HistoryUnavailableReason {
    DATASET_MISSING, DATASET_INCOMPATIBLE, DATASET_BUSY, DATASET_FAILURE, DATASET_CLOSED,
    /** The dataset holds no session at all. */
    EMPTY_DATASET,
    /** Matching sessions exist but none has a committed receipt. */
    NO_COMMITTED_EVIDENCE,
    /** Nothing committed falls inside the requested bounds. */
    NO_MATCHING_EVIDENCE,
    /** Asked about an instrument or source that the snapshot does not cover. */
    OUT_OF_SNAPSHOT_SCOPE,
    /** Real market candidates and excluded sources cannot share one snapshot. */
    MIXED_SOURCE_ELIGIBILITY,
    UNSUPPORTED_VERSION, INVALID_REQUEST,
    /** The trusted reference is missing, unreadable, older than the data or of another dataset. */
    UNVERIFIABLE_INTEGRITY,
    /** A write is recorded as pending: nothing is answered until it is reconciled. */
    RECONCILIATION_REQUIRED,
}

enum class SnapshotInvalidReason {
    WRONG_DATASET, SCHEMA_CHANGED, UNSUPPORTED_VERSION, MANIFEST_INCONSISTENT, SESSION_PREFIX_MISSING,
    RAW_EVIDENCE_MISMATCH, CANONICAL_MISMATCH,
    /** The trusted history does not hold the state this snapshot was captured from. */
    TRUSTED_LINEAGE_MISMATCH,
}

/**
 * What a read of stored evidence is bound to. A specification names bounds only: its answers are verified against what
 * is stored now, and on a V1 dataset rows rewritten consistently with their own fingerprints still satisfy it. A
 * snapshot also names the exact content selected at capture, so a change to that content is refused.
 */
enum class ReadGuarantee { BOUNDS_ONLY, VERIFIED_SNAPSHOT }

enum class IntegrityCategory {
    /** Rows, ledgers or identities that cannot be trusted as stored. */
    STRUCTURE,
    /** Raw evidence that cannot be canonicalized. */
    EVIDENCE,
    /** Stored canonical rows that differ from the replay of their evidence. */
    CANONICAL,
    /** A part of the scope that this reader cannot judge. */
    UNVERIFIED,
}

enum class IntegrityReason(val category: IntegrityCategory) {
    SQLITE_STRUCTURE(IntegrityCategory.STRUCTURE),
    FOREIGN_KEY(IntegrityCategory.STRUCTURE),
    SESSION_IDENTITY(IntegrityCategory.STRUCTURE),
    SESSION_PREFIX(IntegrityCategory.STRUCTURE),
    CORRUPT_RECEIPT(IntegrityCategory.STRUCTURE),
    SOURCE_MISMATCH(IntegrityCategory.STRUCTURE),
    PROVIDER_ID_CONFLICT(IntegrityCategory.EVIDENCE),
    ORPHAN_UPDATE(IntegrityCategory.EVIDENCE),
    CONTRADICTORY_ORIGINAL(IntegrityCategory.EVIDENCE),
    AMBIGUOUS_ORDER(IntegrityCategory.EVIDENCE),
    INVALID_BAR_TIME(IntegrityCategory.EVIDENCE),
    INVALID_BAR_EVIDENCE(IntegrityCategory.EVIDENCE),
    MISSING_REVISION(IntegrityCategory.CANONICAL),
    /** Stored evidence newer than every stored revision of its minute that no revision accounts for. */
    DEFERRED_EVIDENCE(IntegrityCategory.CANONICAL),
    UNSUPPORTED_REVISION(IntegrityCategory.CANONICAL),
    /** The stored history ends before the trusted one. */
    TRUSTED_ROLLBACK(IntegrityCategory.STRUCTURE),
    /** Rows the trusted history accounts for are not stored. */
    TRUSTED_EVIDENCE_MISSING(IntegrityCategory.STRUCTURE),
    /** Stored rows differ from the trusted history, or nothing in it accounts for them. */
    TRUSTED_EVIDENCE_ALTERED(IntegrityCategory.STRUCTURE),
    ORPHAN_REVISION(IntegrityCategory.CANONICAL),
    REVISION_CHAIN(IntegrityCategory.CANONICAL),
    PARENT_FINGERPRINT(IntegrityCategory.CANONICAL),
    LINEAGE_MISMATCH(IntegrityCategory.CANONICAL),
    VALUES_UNSUPPORTED(IntegrityCategory.CANONICAL),
    CORRUPT_REVISION(IntegrityCategory.CANONICAL),
    UNSUPPORTED_VERSION(IntegrityCategory.UNVERIFIED),
    UNSUPPORTED_SOURCE(IntegrityCategory.UNVERIFIED),
    EVIDENCE_CAPACITY(IntegrityCategory.UNVERIFIED),
    /** A stored revision beyond the part of its evidence that can be canonicalized. */
    UNVERIFIABLE_REVISION(IntegrityCategory.UNVERIFIED),
}

/** Safe identifiers only: session, sequence and fingerprints. Never a price, payload or message. */
data class IntegrityFinding(
    val reason: IntegrityReason,
    val sessionId: String? = null,
    val sequence: Long? = null,
    val revisionId: String? = null,
    val contentFingerprint: String? = null,
    val instrumentFingerprint: String? = null,
    val minuteStart: MarketTimestamp? = null,
)

/**
 * Opaque stable continuation, accepted only by the kind of read that produced it. Repository cursors belong to one
 * owner: a reader, or one verified context of it. Anything else, even over the same file or dataset identity, refuses
 * them. Listing cursors also pin the dataset state they started on; bounded queries are bound to their specification,
 * and snapshot reads to the content of their snapshot. Cursors live in memory only.
 */
sealed class HistoryCursor {
    internal data class Sessions(val owner: Any, val boundary: StoredBoundary, val after: String) : HistoryCursor()
    internal data class Instruments(val owner: Any, val boundary: StoredBoundary,
        val after: StoredSeriesKey) : HistoryCursor()
    internal data class Receipts(val owner: Any, val query: String, val session: Int,
        val afterSequence: Long) : HistoryCursor()
    internal data class Minutes(val owner: Any, val query: String, val series: Int, val afterSecond: Long?,
        val afterNano: Long) : HistoryCursor()
    internal data class Series(val query: String, val afterStart: MarketTimestamp) : HistoryCursor()
    internal data class Offset(val query: String, val next: Int) : HistoryCursor()
}

/** Every read distinguishes these outcomes; an empty list is never used to mean a failure. */
sealed class HistoryResult<out T> {
    data class Complete<T>(val value: T) : HistoryResult<T>()
    /** A bounded part. More may remain and [next] resumes exactly after it. */
    data class Partial<T>(val value: T, val next: HistoryCursor) : HistoryResult<T>()
    data class CapacityExceeded(val capacity: HistoryCapacity) : HistoryResult<Nothing>()
    data class InvalidSnapshot(val reason: SnapshotInvalidReason) : HistoryResult<Nothing>()
    data class IntegrityFailure(val findings: List<IntegrityFinding>, val totalFindings: Long) : HistoryResult<Nothing>()
    data class Unavailable(val reason: HistoryUnavailableReason) : HistoryResult<Nothing>()
}

class HistoryPage<T>(items: List<T>) {
    val items: List<T> = frozenList(items)
    override fun equals(other: Any?): Boolean = other is HistoryPage<*> && items == other.items
    override fun hashCode(): Int = items.hashCode()
    override fun toString(): String = "HistoryPage(size=${items.size})"
}

data class DatasetIdentity(val datasetId: DatasetId, val schemaFingerprint: String, val databaseVersion: Int)

/** A committed session prefix as stored now. highWater == null: registered without receipts. */
data class StoredSession(val session: IngestSessionId, val source: MarketSourceIdentity, val highWater: IngestSequence?)

/** A stored series and the event instants of everything stored for it now. Not a snapshot. */
data class StoredInstrument(val instrument: MarketInstrumentIdentity, val source: MarketSourceIdentity,
    val firstEventTime: MarketTimestamp, val lastEventTime: MarketTimestamp)

data class HistorySpan(val first: MarketTimestamp, val last: MarketTimestamp)

/** The revisions of one minute reconstructed from pinned raw evidence. */
data class MinuteRevisions(val instrument: MarketInstrumentIdentity, val source: MarketSourceIdentity,
    val startTime: MarketTimestamp, val revisions: List<CanonicalMarketBar>)

/** The history answer for a read the reader could not give. */
internal fun unreadable(read: MarketRead.Failed): HistoryResult<Nothing> {
    fun unavailable(reason: HistoryUnavailableReason) = HistoryResult.Unavailable(reason)
    fun violated(reason: IntegrityReason) = HistoryResult.IntegrityFailure(listOf(IntegrityFinding(reason)), 1L)
    return when (read.reason) {
        MarketReaderFailure.MISSING -> unavailable(HistoryUnavailableReason.DATASET_MISSING)
        MarketReaderFailure.BUSY -> unavailable(HistoryUnavailableReason.DATASET_BUSY)
        MarketReaderFailure.CLOSED -> unavailable(HistoryUnavailableReason.DATASET_CLOSED)
        MarketReaderFailure.UNSUPPORTED_SCHEMA, MarketReaderFailure.INCOMPATIBLE_SCHEMA,
        MarketReaderFailure.WRONG_DATASET -> unavailable(HistoryUnavailableReason.DATASET_INCOMPATIBLE)
        MarketReaderFailure.FAILURE -> unavailable(HistoryUnavailableReason.DATASET_FAILURE)
        MarketReaderFailure.UNTRUSTED -> when (read.trust) {
            MarketTrustFailure.ROLLED_BACK -> violated(IntegrityReason.TRUSTED_ROLLBACK)
            MarketTrustFailure.EVIDENCE_MISSING -> violated(IntegrityReason.TRUSTED_EVIDENCE_MISSING)
            MarketTrustFailure.EVIDENCE_ALTERED -> violated(IntegrityReason.TRUSTED_EVIDENCE_ALTERED)
            MarketTrustFailure.RECONCILIATION_REQUIRED -> unavailable(HistoryUnavailableReason.RECONCILIATION_REQUIRED)
            MarketTrustFailure.UNVERIFIABLE, null -> unavailable(HistoryUnavailableReason.UNVERIFIABLE_INTEGRITY)
        }
    }
}

/** Bounded retention with an exact total. */
internal class FindingLog(private val capacity: Int) {
    private val retained = mutableListOf<IntegrityFinding>()
    var total = 0L
        private set
    val findings: List<IntegrityFinding> get() = frozenList(retained)
    fun add(finding: IntegrityFinding) {
        total++
        if (retained.size < capacity) retained += finding
    }
    fun failure(): HistoryResult.IntegrityFailure = HistoryResult.IntegrityFailure(findings, total)
}
