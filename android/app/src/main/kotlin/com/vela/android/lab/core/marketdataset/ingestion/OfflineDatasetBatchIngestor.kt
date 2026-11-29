package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*

/** commitUncertain: the append failed at or after COMMIT, so a null appendResult does not mean nothing was stored. */
class DatasetBatchResult(parsed: List<DatasetParseOutcome>, candidates: List<CanonicalMarketBar>,
    quarantine: List<DatasetIngestionDiagnostic>, val appendResult: MarketAppendResult?,
    val storageError: MarketStorageError? = null, val deferred: Int = 0, val commitUncertain: Boolean = false) {
    val parsed: List<DatasetParseOutcome> = frozenList(parsed)
    val candidates: List<CanonicalMarketBar> = frozenList(candidates)
    val quarantine: List<DatasetIngestionDiagnostic> = frozenList(quarantine)
    val committed: Boolean get() = appendResult != null
}

/** Synchronous, all-or-nothing boundary. The caller explicitly opens/closes its separate store.
 * priorEvidence is a bounded complete causal prefix for the logical bars being replayed.
 * Every submitted receipt must be available at the cutoff, so nothing is stored that this evaluation did not
 * validate. Supplied history may extend past the cutoff; replay excludes that part.
 * No queue, clock, background writer, automatic retry, transport or application wiring.
 */
class OfflineDatasetBatchIngestor(private val config: DatasetAdapterConfig) {
    fun ingest(store: MarketDatasetStore, frames: List<DatasetInputFrame>, priorEvidence: List<RawMarketEventEnvelope>,
        cutoff: MarketTimestamp): DatasetBatchResult {
        fun batchIssue(reason: DatasetIngestionReason) = batchDiagnostic(reason, frames, priorEvidence.size, config)
        if (frames.size > MAX_BATCH_FRAMES || priorEvidence.size > MAX_CANONICAL_EVIDENCE ||
            frames.sumOf { it.text.length.toLong() } > MAX_BATCH_CHARS ||
            frames.sumOf { it.contextCount.toLong() } + priorEvidence.size > MAX_CANONICAL_EVIDENCE ||
            frames.sumOf { it.contextCount.toLong() } > MAX_BATCH_RECEIPTS) {
            return DatasetBatchResult(emptyList(), emptyList(), listOf(batchIssue(DatasetIngestionReason.LIMIT_EXCEEDED)), null)
        }
        val parsed = frames.flatMap(AlpacaDatasetParser(config)::parse)
        val quarantine = parsed.filterIsInstance<DatasetParseOutcome.Quarantined>().map { it.diagnostic }.toMutableList()
        // Control frames are explicitly returned, not silently dropped or assigned a raw price identity.
        if (parsed.any { it is DatasetParseOutcome.Control }) quarantine += batchIssue(DatasetIngestionReason.NON_MARKET_BATCH)
        if (quarantine.isNotEmpty()) return DatasetBatchResult(parsed, emptyList(), quarantine, null)
        val receipts = parsed.filterIsInstance<DatasetParseOutcome.Market>().map { it.envelope }
        if (receipts.isEmpty()) return DatasetBatchResult(parsed, emptyList(), listOf(batchIssue(DatasetIngestionReason.NON_MARKET_BATCH)), null)
        // Refused before any storage access: the cutoff is never moved and no receipt is dropped to save the rest.
        val later = receipts.filter { it.availableAt > cutoff }
        if (later.isNotEmpty()) {
            return DatasetBatchResult(parsed, emptyList(), later.map {
                DatasetIngestionDiagnostic(DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF, it.contentFingerprint, null,
                    it.ingestPosition, config.parserVersion, config.source)
            }, null)
        }
        val history = priorEvidence.toList()
        val canonical = MinuteBarCanonicalizer(config).canonicalize(history + receipts, cutoff)
        if (canonical.quarantine.isNotEmpty()) return DatasetBatchResult(parsed, emptyList(), canonical.quarantine, null, deferred = canonical.deferred)
        return try {
            val ordered = receipts.sortedWith(compareBy({ it.ingestPosition.session.value }, { it.ingestPosition.sequence.value }))
            val registrations = ordered.map { IngestSessionRegistration(it.ingestPosition.session, it.source) }.distinct()
            val result = store.append(MarketAppendBatch(registrations, ordered, canonical.bars),
                MarketReplayContext(history, cutoff, config.schemaVersion, config.canonicalizationVersion))
            DatasetBatchResult(parsed, canonical.bars, emptyList(), result, deferred = canonical.deferred)
        } catch (failure: MarketStorageException) {
            val reason = when (failure.code) {
                MarketStorageError.HISTORY_NOT_PERSISTED -> DatasetIngestionReason.HISTORY_NOT_PERSISTED
                MarketStorageError.HISTORY_INCOMPLETE -> DatasetIngestionReason.HISTORY_INCOMPLETE_OR_STALE
                MarketStorageError.EVIDENCE_AFTER_CUTOFF -> DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF
                else -> DatasetIngestionReason.STORAGE_REJECTED
            }
            DatasetBatchResult(parsed, canonical.bars, listOf(batchIssue(reason)), null, failure.code, canonical.deferred,
                failure.commitUncertain)
        }
    }
}
