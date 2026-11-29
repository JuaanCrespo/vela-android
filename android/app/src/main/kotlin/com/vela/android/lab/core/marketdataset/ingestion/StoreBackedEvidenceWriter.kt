package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*

/** Bar receipts one writer can remember. Not a published ingestion limit; callers may only lower it. */
internal const val MAX_WRITER_BAR_HISTORY = 4_096

/**
 * Write path for collected evidence. Every write goes through OfflineDatasetBatchIngestor, which parses,
 * canonicalizes and supplies the replay proof; this class never appends to the store itself.
 *
 * It remembers the bar evidence it committed, bounded and only in memory. After a restart earlier minutes
 * cannot be proven and corrections of them fail closed. The caller owns and closes the store.
 *
 * New evidence may not declare an availability earlier than evidence this instance already committed. That
 * guarantee is per writer instance and in memory: it does not cover another writer, process or a restart.
 *
 * After a write whose outcome is unknown, or that changed storage unasked, the instance is blocked for good: it
 * remembers neither what that write stored nor a safe place to continue. Constructing another writer is not a
 * recovery: what the unknown write left behind has not been reconciled.
 */
class StoreBackedEvidenceWriter(
    private val store: MarketDatasetStore,
    override val config: DatasetAdapterConfig,
    private val barHistoryCapacity: Int = MAX_WRITER_BAR_HISTORY,
) : ValidatedEvidenceWriter {
    private class BarHistory(val evidence: List<RawMarketEventEnvelope>, val revisions: List<CanonicalMarketBar>)
    private class Incoming(val key: LogicalBarIdentity, val event: RawMarketEventEnvelope)

    private val ingestor = OfflineDatasetBatchIngestor(config)
    private val parser = AlpacaDatasetParser(config)
    private val history = HashMap<LogicalBarIdentity, BarHistory>()
    private var retained = 0
    private var latestAvailability: MarketTimestamp? = null
    /** True from the moment storage is asked to change until the outcome is confirmed. One that never is stays true. */
    private var blocked = false

    init { require(barHistoryCapacity in 1..MAX_WRITER_BAR_HISTORY) }

    @Synchronized
    override fun sessionAvailability(session: IngestSessionId): SessionAvailability = if (blocked) {
        SessionAvailability.RECONCILIATION_REQUIRED
    } else try {
        if (store.readHighWater(session) == null) SessionAvailability.UNUSED else SessionAvailability.ALREADY_PERSISTED
    } catch (_: MarketStorageException) { SessionAvailability.UNAVAILABLE }

    override fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp): FrameInspection {
        val count = try { elementCount(text) } catch (rejection: IngestionRejection) {
            return FrameInspection(emptyList(), rejection.reason)
        }
        if (count == 0) return FrameInspection(emptyList(), DatasetIngestionReason.CONTEXT_COUNT)
        // Placeholder positions exist only to run the pure parser; nothing from this pass is persisted.
        val placeholder = IngestSessionId("inspection-only")
        val outcomes = parser.parse(DatasetInputFrame(text, List(count) {
            DatasetReceiptContext(IngestPosition(placeholder, IngestSequence(it.toLong())), receivedAt, availableAt, it)
        }))
        return FrameInspection(outcomes.map { outcome ->
            when (outcome) {
                is DatasetParseOutcome.Market -> InspectedElement.Market(outcome.envelope.instrument.providerSymbol.value,
                    outcome.envelope.eventType, outcome.envelope.eventTime)
                is DatasetParseOutcome.Control -> InspectedElement.Control(outcome.kind)
                is DatasetParseOutcome.Quarantined -> InspectedElement.Invalid(outcome.diagnostic.reason)
            }
        })
    }

    @Synchronized
    override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
        receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult {
        // Before anything else: a blocked writer neither reads nor writes, whatever the frame claims.
        if (blocked) return rejected(EvidenceRejection.RECONCILIATION_PENDING)
        val count = try { elementCount(text) } catch (_: IngestionRejection) { return rejected(EvidenceRejection.INVALID_INPUT) }
        if (count == 0 || inputOrdinal < 0 || firstSequence.value > Long.MAX_VALUE - count) {
            return rejected(EvidenceRejection.INVALID_INPUT)
        }
        val frame = DatasetInputFrame(text, List(count) {
            DatasetReceiptContext(IngestPosition(session, IngestSequence(firstSequence.value + it)), receivedAt, availableAt, inputOrdinal)
        })
        val incoming = parser.parse(frame).filterIsInstance<DatasetParseOutcome.Market>().map { it.envelope }
        if (incoming.size != count) return rejected(EvidenceRejection.INVALID_INPUT)
        val watermark = latestAvailability
        if (watermark != null && incoming.any { it.availableAt < watermark } && addsEvidence(session, firstSequence, count)) {
            return rejected(EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION)
        }

        val bars = incoming.mapNotNull { event -> minuteKey(event)?.let { Incoming(it, event) } }
        val keys = bars.map { it.key }.distinct()
        val known = keys.mapNotNull { history[it] }
        val prior = known.flatMap { it.evidence }
        if (retained + bars.size > barHistoryCapacity || prior.size + count > MAX_CANONICAL_EVIDENCE) {
            return rejected(EvidenceRejection.BAR_HISTORY_CAPACITY)
        }
        superseded(bars)?.let { return it }
        // Nothing is deferred: every receipt that can be persisted is replayed and validated in this operation.
        val cutoff = (prior + incoming).maxOf { it.availableAt }
        // Blocked until this write is confirmed: anything that escapes from here on leaves the writer blocked.
        blocked = true
        val result = try { ingestor.ingest(store, listOf(frame), prior, cutoff) }
        catch (_: RuntimeException) { return EvidenceWriteResult.Unconfirmed }
        val append = result.appendResult
        if (append == null) {
            // A failure at or after COMMIT proves nothing, whatever the high water later says.
            if (result.commitUncertain) return EvidenceWriteResult.Unconfirmed
            return confirmUnchanged(session, firstSequence, classify(result, bars)).also {
                if (it.outcome == PersistenceOutcome.CONFIRMED_ROLLBACK_OR_REJECTION) blocked = false
            }
        }
        if (append.insertedReceipts != count || append.retriedReceipts != 0) {
            // Positions already existed. Only a transaction that inserted nothing at all is a no-op retry.
            if (append.insertedReceipts == 0 && append.insertedRevisions == 0) {
                blocked = false
                return rejected(EvidenceRejection.IDENTICAL_RECEIPT_RETRY)
            }
            advance(incoming)
            return EvidenceWriteResult.StateChanged(append.insertedReceipts, append.insertedRevisions)
        }
        advance(incoming)

        val earlier = known.flatMap { it.revisions }.map { it.revisionIdentity }.toSet()
        val created = result.candidates.filter { it.revisionIdentity !in earlier }
        val acknowledged = incoming.map { event ->
            val revision = created.firstOrNull { bar -> bar.evidence.references.any { it.ingestPosition == event.ingestPosition } }
            val kind = when {
                event.payload !is RawMarketPayload.Bar -> AcknowledgedKind.NON_BAR
                revision == null -> AcknowledgedKind.DUPLICATE_BAR
                revision.revision.number == 0L -> AcknowledgedKind.NEW_BAR
                else -> AcknowledgedKind.BAR_CORRECTION
            }
            AcknowledgedReceipt(event.ingestPosition, event.instrument.providerSymbol.value, event.eventType,
                event.eventTime, event.availableAt, kind)
        }
        for (key in keys) {
            history[key] = BarHistory(history[key]?.evidence.orEmpty() + bars.filter { it.key == key }.map { it.event },
                result.candidates.filter { it.identity == key })
        }
        retained += bars.size
        blocked = false
        return EvidenceWriteResult.Committed(acknowledged)
    }

    private fun rejected(rejection: EvidenceRejection) = EvidenceWriteResult.Rejected(rejection)

    /** False only for a pure retry of positions already committed. Unreadable state counts as new evidence. */
    private fun addsEvidence(session: IngestSessionId, firstSequence: IngestSequence, count: Int): Boolean {
        val water = try { store.readHighWater(session) } catch (_: MarketStorageException) { return true }
        return water == null || firstSequence.value + count - 1 > water.value
    }

    private fun advance(committed: List<RawMarketEventEnvelope>) {
        val latest = committed.maxOf { it.availableAt }
        latestAvailability = latestAvailability?.let { maxOf(it, latest) } ?: latest
    }

    private fun elementCount(text: String): Int = when (val root = LosslessDatasetJson(text).parse()) {
        is LosslessDatasetJson.Value.ArrayValue -> root.items.size
        is LosslessDatasetJson.Value.ObjectValue -> 1
        else -> reject(DatasetIngestionReason.MALFORMED_JSON)
    }

    private fun minuteKey(event: RawMarketEventEnvelope): LogicalBarIdentity? =
        if (event.payload is RawMarketPayload.Bar && BarInterval.ONE_MINUTE.isBoundary(event.eventTime))
            LogicalBarIdentity(event.instrument, event.source, BarInterval.ONE_MINUTE, event.eventTime) else null

    private fun sameValues(event: RawMarketEventEnvelope, bar: CanonicalMarketBar): Boolean {
        val payload = event.payload as RawMarketPayload.Bar
        return payload.open.exact == bar.open && payload.high.exact == bar.high && payload.low.exact == bar.low &&
            payload.close.exact == bar.close && payload.volume?.exact == bar.volume && payload.tradeCount == bar.tradeCount &&
            payload.vwap?.exact == bar.vwap
    }

    /**
     * Collector admission rule, stricter than canonicalization V1: exact content that a later revision already
     * replaced is ambiguous between a redelivery and a reversal, and the provider supplies no order. Fail closed.
     */
    private fun superseded(bars: List<Incoming>): EvidenceWriteResult.Rejected? {
        for (item in bars) {
            val known = history[item.key] ?: continue
            val head = known.revisions.lastOrNull() ?: continue
            // A position that already exists is a retry or a sequence conflict, not a new delivery.
            if (known.evidence.any { it.ingestPosition == item.event.ingestPosition }) continue
            if (known.evidence.any { it.contentFingerprint == item.event.contentFingerprint } && !sameValues(item.event, head)) {
                return EvidenceWriteResult.Rejected(
                    if (item.event.eventType == RawMarketEventType.BAR) EvidenceRejection.ORIGINAL_REDELIVERED_AFTER_CORRECTION
                    else EvidenceRejection.SUPERSEDED_UPDATE_REDELIVERED, contentAlreadyStored = true)
            }
        }
        return null
    }

    /** Explains a refusal already made by the ingestor or the store. It never turns a refusal into acceptance. */
    private fun classify(result: DatasetBatchResult, bars: List<Incoming>): EvidenceRejection {
        result.storageError?.let { error ->
            return when (error) {
                MarketStorageError.SQL_BUSY -> EvidenceRejection.STORAGE_BUSY
                MarketStorageError.REVISION_CONFLICT -> rewriteReason(bars)
                MarketStorageError.HISTORY_INCOMPLETE, MarketStorageError.HISTORY_NOT_PERSISTED -> EvidenceRejection.HISTORY_NOT_PROVABLE
                MarketStorageError.PROVIDER_ID_CONFLICT -> EvidenceRejection.PROVIDER_ID_CONFLICT
                MarketStorageError.SESSION_CONFLICT, MarketStorageError.SEQUENCE_GAP,
                MarketStorageError.RECEIPT_CONFLICT -> EvidenceRejection.SESSION_SEQUENCE_CONFLICT
                MarketStorageError.SQL_FAILURE, MarketStorageError.CLOSED -> EvidenceRejection.STORAGE_FAILURE
                MarketStorageError.EVIDENCE_AFTER_CUTOFF -> EvidenceRejection.EVIDENCE_AFTER_CUTOFF
                MarketStorageError.UNSUPPORTED_SCHEMA, MarketStorageError.INCOMPATIBLE_SCHEMA, MarketStorageError.WRONG_DATASET,
                MarketStorageError.REVISION_PARENT, MarketStorageError.LINEAGE_CONFLICT,
                MarketStorageError.DATA_INTEGRITY_ERROR -> EvidenceRejection.STORAGE_INTEGRITY
            }
        }
        return when (result.quarantine.firstOrNull()?.reason) {
            DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION -> when {
                // Without bars in the frame, only a repeated provider native identity can contradict.
                bars.isEmpty() -> EvidenceRejection.PROVIDER_ID_CONFLICT
                redeliveredOriginal(bars) -> EvidenceRejection.ORIGINAL_REDELIVERED_AFTER_CORRECTION
                else -> EvidenceRejection.CONTRADICTORY_PROVIDER_CONTENT
            }
            DatasetIngestionReason.REVISION_PARENT_UNRESOLVED ->
                if (bars.any { it.event.eventType == RawMarketEventType.BAR_UPDATE && history[it.key] != null })
                    EvidenceRejection.UPDATE_ORDERED_BEFORE_ORIGINAL else EvidenceRejection.UNRESOLVED_PARENT
            DatasetIngestionReason.AMBIGUOUS_REVISION_ORDER -> EvidenceRejection.AMBIGUOUS_REVISION_ORDER
            DatasetIngestionReason.RECEIPT_CONTRADICTION -> EvidenceRejection.SESSION_SEQUENCE_CONFLICT
            DatasetIngestionReason.LIMIT_EXCEEDED -> EvidenceRejection.BAR_HISTORY_CAPACITY
            DatasetIngestionReason.INVALID_TIMESTAMP -> EvidenceRejection.INVALID_TIMESTAMP
            DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF -> EvidenceRejection.EVIDENCE_AFTER_CUTOFF
            else -> EvidenceRejection.INVALID_INPUT
        }
    }

    private fun redeliveredOriginal(bars: List<Incoming>) = bars.any { item ->
        val revisions = history[item.key]?.revisions.orEmpty()
        item.event.eventType == RawMarketEventType.BAR && revisions.size > 1 && sameValues(item.event, revisions.first())
    }

    /** A receipt that would change a committed revision. The committed revision stays; the receipt is refused. */
    private fun rewriteReason(bars: List<Incoming>): EvidenceRejection {
        if (bars.none { history[it.key] != null }) return EvidenceRejection.HISTORY_NOT_PROVABLE
        val tied = bars.any { item ->
            history[item.key]?.revisions.orEmpty().any { revision ->
                revision.evidence.references.any {
                    it.availableAt == item.event.availableAt && it.receivedAt == item.event.receivedAt &&
                        item.event.ingestPosition.session.value < it.ingestPosition.session.value
                }
            }
        }
        return if (tied) EvidenceRejection.AMBIGUOUS_CROSS_SESSION_ORDER
        else EvidenceRejection.LATE_EVIDENCE_WOULD_REWRITE_COMMITTED
    }

    /**
     * After a refusal raised before COMMIT, re-reads the high-water as a second check. An unreadable or moved value is
     * never reported as "not stored": a failed verification does not prove a failed transaction.
     */
    private fun confirmUnchanged(session: IngestSessionId, firstSequence: IngestSequence,
        rejection: EvidenceRejection): EvidenceWriteResult {
        // A sequence conflict expects a different high-water; a database busy before COMMIT never ran the write.
        if (rejection == EvidenceRejection.SESSION_SEQUENCE_CONFLICT || rejection == EvidenceRejection.STORAGE_BUSY) {
            return rejected(rejection)
        }
        val expected = if (firstSequence.value == 0L) null else IngestSequence(firstSequence.value - 1)
        val unchanged = try { store.readHighWater(session) == expected } catch (_: MarketStorageException) { false }
        return if (unchanged) rejected(rejection) else EvidenceWriteResult.Unconfirmed
    }
}
