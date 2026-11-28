package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*

/** Version 1 semantics are pinned; neither physical schema V1 nor domain identity changes here. */
data class DatasetAdapterConfig(val source: MarketSourceIdentity, val assetClass: DatasetAssetClass,
    val parserVersion: ParserVersion = ParserVersion(1), val schemaVersion: DatasetSchemaVersion = DatasetSchemaVersion(1),
    val canonicalizationVersion: CanonicalizationVersion = CanonicalizationVersion(1))

data class DatasetReceiptContext(val position: IngestPosition, val receivedAt: MarketTimestamp,
    val availableAt: MarketTimestamp, val inputOrdinal: Int) {
    init { require(inputOrdinal >= 0) }
}

/** One context per top-level array element, including control elements. No sequence/clock allocator. */
class DatasetInputFrame(val text: String, contexts: List<DatasetReceiptContext>) {
    val contextCount: Int = contexts.size
    // Oversized containers retain the count, NOT a truncated prefix; parser/batch explicitly reject them.
    val contextLimitExceeded: Boolean = contextCount > MAX_BATCH_RECEIPTS
    val contexts: List<DatasetReceiptContext> = if (contextLimitExceeded) emptyList() else frozenList(contexts)
}

enum class DatasetIngestionReason {
    MALFORMED_JSON, LIMIT_EXCEEDED, CONTEXT_COUNT, WRONG_SOURCE, UNSUPPORTED_VERSION,
    MISSING_SYMBOL, INVALID_FIELD, INVALID_DECIMAL, EXPONENT_UNREPRESENTABLE_V1, INVALID_TIMESTAMP,
    MATERIAL_FIELDS_UNSUPPORTED_V1, UNKNOWN_EVENT_TYPE, INVALID_AVAILABILITY,
    RECEIPT_CONTRADICTION, PROVIDER_CONTENT_CONTRADICTION, REVISION_PARENT_UNRESOLVED,
    AMBIGUOUS_REVISION_ORDER, HISTORY_NOT_PERSISTED, NON_MARKET_BATCH, STORAGE_REJECTED,
    HISTORY_INCOMPLETE_OR_STALE,
    /** A submitted receipt is available only after the evaluation cutoff: the whole batch is refused. */
    EVIDENCE_AFTER_CUTOFF,
}

/** In-memory quarantine only. Never carries source text, an exception message or a credential. */
data class DatasetIngestionDiagnostic(val reason: DatasetIngestionReason, val frameFingerprint: MarketFingerprint,
    val inputOrdinal: Int?, val receipt: IngestPosition?, val parserVersion: ParserVersion,
    val source: MarketSourceIdentity, val batch: DatasetRejectedBatchSummary? = null)

/** Exact rejected frame/history counts; correlation hashes only a bounded prefix, not the full rejected batch. */
data class DatasetRejectedBatchSummary(val rejectedFrames: Int, val suppliedHistoryItems: Int,
    val inspectedFrames: Int, val inspectedTextCodeUnits: Int, val summaryTruncated: Boolean)

enum class DatasetControlKind { CONNECTED, AUTHENTICATED, CONNECTION_STATUS, SUBSCRIPTION, PROVIDER_ERROR, UNKNOWN }
sealed class DatasetParseOutcome {
    data class Market(val envelope: RawMarketEventEnvelope) : DatasetParseOutcome()
    data class Control(val kind: DatasetControlKind, val frameFingerprint: MarketFingerprint,
        val inputOrdinal: Int?, val source: MarketSourceIdentity) : DatasetParseOutcome()
    data class Quarantined(val diagnostic: DatasetIngestionDiagnostic) : DatasetParseOutcome()
}

internal const val MAX_FRAME_CHARS = 16_384
internal const val MAX_BATCH_FRAMES = 128
internal const val MAX_BATCH_CHARS = 65_536
internal const val MAX_BATCH_RECEIPTS = 128
internal const val MAX_CANONICAL_EVIDENCE = 512

internal fun safeFrameFingerprint(text: String): MarketFingerprint {
    // Encode code units explicitly: malformed UTF-16 must not collapse through UTF-8 replacement.
    val prefix = buildString {
        for (index in 0 until minOf(text.length, MAX_FRAME_CHARS)) append(text[index].code.toString(16).padStart(4, '0'))
    }
    return MarketFingerprint.ofCanonical(record("dataset-frame-v1-utf16", text.length.toString(), prefix))
}

internal fun batchDiagnostic(reason: DatasetIngestionReason, frames: List<DatasetInputFrame>,
    historySize: Int, config: DatasetAdapterConfig): DatasetIngestionDiagnostic {
    val inspected = minOf(frames.size, MAX_BATCH_FRAMES)
    var budget = MAX_FRAME_CHARS
    var truncated = inspected < frames.size
    val fields = mutableListOf(frames.size.toString(), historySize.toString())
    for (index in 0 until inspected) {
        val frame = frames[index]
        val length = minOf(frame.text.length, budget)
        val codeUnits = buildString {
            for (offset in 0 until length) append(frame.text[offset].code.toString(16).padStart(4, '0'))
        }
        fields += record("frame-summary", frame.text.length.toString(), frame.contextCount.toString(), codeUnits)
        budget -= length
        if (length < frame.text.length) truncated = true
    }
    val context = if (inspected == 0) null else frames[0].contexts.firstOrNull()
    return diagnostic(reason, MarketFingerprint.ofCanonical(record("offline-batch-summary-v1", *fields.toTypedArray())), context, config)
        .copy(batch = DatasetRejectedBatchSummary(frames.size, historySize, inspected, MAX_FRAME_CHARS - budget, truncated))
}

internal fun diagnostic(reason: DatasetIngestionReason, fingerprint: MarketFingerprint,
    context: DatasetReceiptContext?, config: DatasetAdapterConfig) = DatasetIngestionDiagnostic(
    reason, fingerprint, context?.inputOrdinal, context?.position, config.parserVersion, config.source)

internal fun supportedSource(config: DatasetAdapterConfig): Boolean = config.source.provider == MarketProviderId.ALPACA && when {
    config.source.feed == MarketFeedId.IEX -> config.source.sourceClass == MarketSourceClass.REAL_PROVIDER && config.assetClass == DatasetAssetClass.EQUITY
    config.source.feed == MarketFeedId.TEST -> config.source.sourceClass == MarketSourceClass.SYNTHETIC && config.assetClass == DatasetAssetClass.SYNTHETIC
    config.source.feed == MarketFeedId.UNKNOWN -> config.source.sourceClass == MarketSourceClass.UNKNOWN && config.assetClass == DatasetAssetClass.UNKNOWN
    else -> false
}

internal class IngestionRejection(val reason: DatasetIngestionReason) : IllegalArgumentException(reason.name)
internal fun reject(reason: DatasetIngestionReason): Nothing = throw IngestionRejection(reason)
