package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason

/** What happened to a session. A terminal kind ends it for good: its identity is never reused or reopened. */
enum class SessionEventKind(val terminal: Boolean = false) {
    STARTED, ACTIVATED, CONNECTION_LOST, CONNECTION_RECOVERED,
    /** Diagnostics as observed so far. */
    CHECKPOINT,
    STOPPED(true), FAILED(true),
    /** Recorded by recovery for a session that never ended, for example because the process died. */
    INTERRUPTED(true),
    /** Closed in order, its collection continuing in a new session. */
    ROTATED(true),
}

/** One durable fact about a session. at is a claimed time. detail is a bounded encoded record, never provider data. */
data class SessionEvent(val session: IngestSessionId, val number: Long, val kind: SessionEventKind,
    val at: MarketTimestamp, val detail: String) {
    init { require(number >= 0 && detail.length <= MAX_DETAIL) }
    companion object { const val MAX_DETAIL = 8_192 }
}

/** What a session was subscribed to when it started. */
data class SessionScope(
    val source: MarketSourceIdentity,
    val assetClass: DatasetAssetClass,
    val symbols: List<String>,
    val admissionPolicyVersion: Int,
    val qualityPolicyVersion: Int,
    /** The session whose collection this one continues. */
    val continuationOf: IngestSessionId?,
) {
    fun encode(): String = Fields.encode("scope-v1", listOf(
        "provider" to source.provider.code, "feed" to source.feed.code, "class" to source.sourceClass.name,
        "asset" to assetClass.name, "symbols" to symbols.joinToString(",") { Fields.hex(it) },
        "admission" to admissionPolicyVersion.toString(), "quality" to qualityPolicyVersion.toString(),
        "continues" to (continuationOf?.let { Fields.hex(it.value) } ?: "-")))

    companion object {
        /** null: not a record this version writes. */
        fun decode(text: String): SessionScope? = Fields.decode("scope-v1", text) { value ->
            SessionScope(
                MarketSourceIdentity(MarketProviderId(value("provider")), MarketFeedId(value("feed")),
                    MarketSourceClass.valueOf(value("class"))),
                DatasetAssetClass.valueOf(value("asset")),
                value("symbols").split(',').map { Fields.unhex(it) },
                value("admission").toInt(), value("quality").toInt(),
                value("continues").let { if (it == "-") null else IngestSessionId(Fields.unhex(it)) })
        }?.takeIf { it.encode() == text }
    }
}

/**
 * Diagnostics of one session as its collector observed them: exact counters and typed reason counts. It holds no
 * provider payload, credential or account data. It is as complete as the moment it was recorded: only the record
 * written when a session ends covers the whole session.
 *
 * Every count belongs to this session alone, so counts of the sessions of one collection add up without repetition:
 * a loss of connection a session inherited from its predecessor is not an interruption of its own. A record is written
 * as durable-diagnostics-v1, and as durable-diagnostics-v2 only when it has something version 1 cannot say.
 *
 * A continuation also counts the input its predecessor answered while the continuation was being recorded.
 */
data class DurableDiagnostics(
    val offered: Long, val committedFrames: Long, val controlFrames: Long, val rejectedFrames: Long,
    val overflowFrames: Long, val discardedFrames: Long, val outsideCollectionFrames: Long, val acceptedReceipts: Long,
    val connectionInterruptions: Long, val providerErrors: Long, val unrecordedEvents: Long,
    val reconciliationFrames: Long, val unconfirmedFrames: Long, val abortedFrames: Long, val pendingFrames: Long,
    /** Recorded refusals and irregularities by type. Counts of retained diagnostics only. */
    val reasons: Map<QualityReason, Long>,
    /** The bounded in-memory log lost events, so the reason counts do not cover everything. */
    val detailTruncated: Boolean,
    val persistenceUnconfirmed: Boolean,
    val processingAborted: Boolean,
    /** The session began with the connection already lost. */
    val inheritedInterruptions: Long = 0,
    /** Connection changes the session took that are not among its events and never will be. */
    val unrecordedConnectionChanges: Long = 0,
) {
    private fun counters() = listOf("offered" to offered, "committed" to committedFrames, "control" to controlFrames,
        "rejected" to rejectedFrames, "overflow" to overflowFrames, "discarded" to discardedFrames,
        "outside" to outsideCollectionFrames, "receipts" to acceptedReceipts, "interruptions" to connectionInterruptions,
        "providererrors" to providerErrors, "unrecorded" to unrecordedEvents, "reconciliation" to reconciliationFrames,
        "unconfirmed" to unconfirmedFrames, "aborted" to abortedFrames, "pending" to pendingFrames)

    fun encode(): String {
        val connection = if (inheritedInterruptions == 0L && unrecordedConnectionChanges == 0L) emptyList()
            else listOf("inherited" to inheritedInterruptions, "unrecordedchanges" to unrecordedConnectionChanges)
        return Fields.encode(if (connection.isEmpty()) VERSION_1 else VERSION_2,
            (counters() + connection).map { it.first to it.second.toString() } +
                listOf("reasons" to (reasons.entries.sortedBy { it.key.ordinal }
                    .joinToString(",") { "${it.key.name}:${it.value}" }.ifEmpty { "-" }),
                    "truncated" to detailTruncated.toString(), "uncertain" to persistenceUnconfirmed.toString(),
                    "abortedprocessing" to processingAborted.toString()))
    }

    operator fun plus(other: DurableDiagnostics) = combine(other, 1)

    /** What was counted since [earlier] was observed of the same session. */
    operator fun minus(earlier: DurableDiagnostics) = combine(earlier, -1)

    private fun combine(other: DurableDiagnostics, sign: Long): DurableDiagnostics {
        fun sum(mine: Long, theirs: Long) = maxOf(0L, mine + sign * theirs)
        val counted = (reasons.keys + other.reasons.keys).associateWith {
            sum(reasons[it] ?: 0L, other.reasons[it] ?: 0L)
        }.filterValues { it > 0L }
        // A flag that was ever raised stays raised in a sum; a difference reports only what is newly raised.
        fun flag(mine: Boolean, theirs: Boolean) = if (sign > 0) mine || theirs else mine && !theirs
        return DurableDiagnostics(sum(offered, other.offered), sum(committedFrames, other.committedFrames),
            sum(controlFrames, other.controlFrames), sum(rejectedFrames, other.rejectedFrames),
            sum(overflowFrames, other.overflowFrames), sum(discardedFrames, other.discardedFrames),
            sum(outsideCollectionFrames, other.outsideCollectionFrames), sum(acceptedReceipts, other.acceptedReceipts),
            sum(connectionInterruptions, other.connectionInterruptions), sum(providerErrors, other.providerErrors),
            sum(unrecordedEvents, other.unrecordedEvents), sum(reconciliationFrames, other.reconciliationFrames),
            sum(unconfirmedFrames, other.unconfirmedFrames), sum(abortedFrames, other.abortedFrames),
            sum(pendingFrames, other.pendingFrames), counted, flag(detailTruncated, other.detailTruncated),
            flag(persistenceUnconfirmed, other.persistenceUnconfirmed), flag(processingAborted, other.processingAborted),
            sum(inheritedInterruptions, other.inheritedInterruptions),
            sum(unrecordedConnectionChanges, other.unrecordedConnectionChanges))
    }

    /** Anything recorded that keeps a session from reading as free of problems. */
    val hasProblems: Boolean get() = rejectedFrames > 0 || overflowFrames > 0 || discardedFrames > 0 ||
        connectionInterruptions > 0 || providerErrors > 0 || unrecordedEvents > 0 || reconciliationFrames > 0 ||
        unconfirmedFrames > 0 || abortedFrames > 0 || detailTruncated || persistenceUnconfirmed || processingAborted ||
        inheritedInterruptions > 0 || unrecordedConnectionChanges > 0 || reasons.keys.any { it.degrades }

    companion object {
        private const val VERSION_1 = "durable-diagnostics-v1"
        private const val VERSION_2 = "durable-diagnostics-v2"

        /** null: not a record this application writes. */
        fun decode(text: String): DurableDiagnostics? = decode(text, VERSION_1) ?: decode(text, VERSION_2)

        private fun decode(text: String, version: String): DurableDiagnostics? = Fields.decode(version, text) { value ->
            fun long(name: String) = value(name).toLong().also { require(it >= 0) }
            fun flag(name: String) = value(name).toBooleanStrict()
            val offered = long("offered"); val committed = long("committed"); val control = long("control")
            val rejected = long("rejected"); val overflow = long("overflow"); val discarded = long("discarded")
            val outside = long("outside"); val receipts = long("receipts"); val interruptions = long("interruptions")
            val errors = long("providererrors"); val unrecorded = long("unrecorded"); val reconciliation = long("reconciliation")
            val unconfirmed = long("unconfirmed"); val aborted = long("aborted"); val pending = long("pending")
            val reasons = value("reasons").let { stored ->
                if (stored == "-") emptyMap() else stored.split(',').associate {
                    val parts = it.split(':')
                    require(parts.size == 2)
                    QualityReason.valueOf(parts[0]) to parts[1].toLong()
                }
            }
            val second = version == VERSION_2
            DurableDiagnostics(offered, committed, control, rejected, overflow, discarded, outside, receipts, interruptions,
                errors, unrecorded, reconciliation, unconfirmed, aborted, pending, reasons, flag("truncated"),
                flag("uncertain"), flag("abortedprocessing"), if (second) long("inherited") else 0L,
                if (second) long("unrecordedchanges") else 0L)
        }?.takeIf { it.encode() == text }
    }
}

/** "version;key=value;..." with keys in a fixed order. Text values are written as the hex of their UTF-8 bytes. */
internal object Fields {
    fun encode(version: String, fields: List<Pair<String, String>>): String =
        (listOf(version) + fields.map { "${it.first}=${it.second}" }).joinToString(";")

    fun <T> decode(version: String, text: String, build: ((String) -> String) -> T): T? = try {
        val parts = text.split(';')
        require(parts.first() == version)
        val values = parts.drop(1).associate {
            val at = it.indexOf('=')
            require(at > 0)
            it.substring(0, at) to it.substring(at + 1)
        }
        build { name -> requireNotNull(values[name]) }
    } catch (_: IllegalArgumentException) { null }

    fun hex(value: String): String = value.toByteArray(Charsets.UTF_8).joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }

    fun unhex(text: String): String {
        require(text.isNotEmpty() && text.length % 2 == 0)
        return String(ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, Charsets.UTF_8)
    }
}

/**
 * RECORDED_WITHOUT_PROBLEMS speaks only about what was recorded: it never says the provider data is complete, and
 * missing minutes are not durable information.
 */
enum class DurableSessionQuality { REVIEW_REQUIRED, PROBLEMS_RECORDED, NO_DATA, RECORDED_WITHOUT_PROBLEMS }

enum class DurableLimitation {
    /** The session has no final record: what happened after the last checkpoint is unknown. */
    DIAGNOSTICS_UNAVAILABLE_AFTER_LAST_CHECKPOINT,
    /** No diagnostics were ever recorded for this session. */
    DIAGNOSTICS_UNAVAILABLE,
    DIAGNOSTIC_DETAIL_TRUNCATED,
    /** Gaps and per-symbol coverage are not stored. */
    COVERAGE_NOT_DURABLE,
    PROVIDER_COMPLETENESS_NOT_PROVEN,
    NO_TRADING_OR_TRAINING_AUTHORIZATION,
}

/**
 * One session as the authenticated dataset records it. The receipt facts are exact: they come from the committed rows.
 * diagnostics is what its collector last recorded, null when nothing was: unknown is never zero.
 */
data class DurableSessionRecord(
    val session: IngestSessionId,
    val scope: SessionScope?,
    /** The terminal event, or null while the session has not ended. */
    val ended: SessionEventKind?,
    val startedAt: MarketTimestamp,
    val endedAt: MarketTimestamp?,
    val activated: Boolean,
    val committedReceipts: Long,
    val lastSequence: Long?,
    val lastReceivedAt: MarketTimestamp?,
    val lastAvailableAt: MarketTimestamp?,
    val diagnostics: DurableDiagnostics?,
    /** The diagnostics are the final ones of the session. */
    val diagnosticsFinal: Boolean,
    /** The session's events hold a loss of connection, whatever its diagnostics say. */
    val connectionLossRecorded: Boolean = false,
) {
    val quality: DurableSessionQuality get() = when {
        // An end recorded by recovery, or no end at all, leaves what happened open to review.
        ended == null || ended == SessionEventKind.INTERRUPTED || diagnostics?.persistenceUnconfirmed == true ||
            diagnostics?.processingAborted == true -> DurableSessionQuality.REVIEW_REQUIRED
        ended == SessionEventKind.FAILED || diagnostics == null || !diagnosticsFinal || diagnostics.hasProblems ||
            connectionLossRecorded -> DurableSessionQuality.PROBLEMS_RECORDED
        committedReceipts == 0L -> DurableSessionQuality.NO_DATA
        else -> DurableSessionQuality.RECORDED_WITHOUT_PROBLEMS
    }

    val limitations: List<DurableLimitation> get() = buildList {
        if (diagnostics == null) add(DurableLimitation.DIAGNOSTICS_UNAVAILABLE)
        else if (!diagnosticsFinal) add(DurableLimitation.DIAGNOSTICS_UNAVAILABLE_AFTER_LAST_CHECKPOINT)
        if (diagnostics?.detailTruncated == true) add(DurableLimitation.DIAGNOSTIC_DETAIL_TRUNCATED)
        add(DurableLimitation.COVERAGE_NOT_DURABLE)
        add(DurableLimitation.PROVIDER_COMPLETENESS_NOT_PROVEN)
        add(DurableLimitation.NO_TRADING_OR_TRAINING_AUTHORIZATION)
    }
}
