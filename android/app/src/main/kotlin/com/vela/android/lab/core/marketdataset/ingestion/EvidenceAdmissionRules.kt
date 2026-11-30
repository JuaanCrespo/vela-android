package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*

/**
 * The collector's admission rules, shared by every validated writer. Pure: nothing here reads or writes storage; a
 * writer supplies the committed history of a minute from wherever it can prove it.
 */
internal object EvidenceAdmissionRules {
    /** The committed bar receipts of one minute and the revisions they produced, in revision order. */
    class MinuteHistory(val evidence: List<RawMarketEventEnvelope>, val revisions: List<CanonicalMarketBar>)

    class IncomingBar(val key: LogicalBarIdentity, val event: RawMarketEventEnvelope)

    /** The number of top level elements, each of which needs its own receipt position. */
    fun elementCount(text: String): Int = when (val root = LosslessDatasetJson(text).parse()) {
        is LosslessDatasetJson.Value.ArrayValue -> root.items.size
        is LosslessDatasetJson.Value.ObjectValue -> 1
        else -> reject(DatasetIngestionReason.MALFORMED_JSON)
    }

    fun inspect(parser: AlpacaDatasetParser, text: String, receivedAt: MarketTimestamp,
        availableAt: MarketTimestamp): FrameInspection {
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

    fun minuteKey(event: RawMarketEventEnvelope): LogicalBarIdentity? =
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
    fun superseded(bars: List<IncomingBar>,
        history: (LogicalBarIdentity) -> MinuteHistory?): EvidenceWriteResult.Rejected? {
        for (item in bars) {
            val known = history(item.key) ?: continue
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

    /** Names a refusal the canonicalizer already made. It never turns a refusal into acceptance. */
    fun canonicalRefusal(reason: DatasetIngestionReason?, bars: List<IncomingBar>,
        history: (LogicalBarIdentity) -> MinuteHistory?): EvidenceRejection = when (reason) {
        DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION -> when {
            // Without bars in the frame, only a repeated provider native identity can contradict.
            bars.isEmpty() -> EvidenceRejection.PROVIDER_ID_CONFLICT
            redeliveredOriginal(bars, history) -> EvidenceRejection.ORIGINAL_REDELIVERED_AFTER_CORRECTION
            else -> EvidenceRejection.CONTRADICTORY_PROVIDER_CONTENT
        }
        DatasetIngestionReason.REVISION_PARENT_UNRESOLVED ->
            if (bars.any { it.event.eventType == RawMarketEventType.BAR_UPDATE && history(it.key) != null })
                EvidenceRejection.UPDATE_ORDERED_BEFORE_ORIGINAL else EvidenceRejection.UNRESOLVED_PARENT
        DatasetIngestionReason.AMBIGUOUS_REVISION_ORDER -> EvidenceRejection.AMBIGUOUS_REVISION_ORDER
        DatasetIngestionReason.RECEIPT_CONTRADICTION -> EvidenceRejection.SESSION_SEQUENCE_CONFLICT
        DatasetIngestionReason.LIMIT_EXCEEDED -> EvidenceRejection.BAR_HISTORY_CAPACITY
        DatasetIngestionReason.INVALID_TIMESTAMP -> EvidenceRejection.INVALID_TIMESTAMP
        DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF -> EvidenceRejection.EVIDENCE_AFTER_CUTOFF
        else -> EvidenceRejection.INVALID_INPUT
    }

    private fun redeliveredOriginal(bars: List<IncomingBar>,
        history: (LogicalBarIdentity) -> MinuteHistory?) = bars.any { item ->
        val revisions = history(item.key)?.revisions.orEmpty()
        item.event.eventType == RawMarketEventType.BAR && revisions.size > 1 && sameValues(item.event, revisions.first())
    }

    /** A receipt that would change a committed revision. The committed revision stays; the receipt is refused. */
    fun rewriteReason(bars: List<IncomingBar>, history: (LogicalBarIdentity) -> MinuteHistory?): EvidenceRejection {
        if (bars.none { history(it.key) != null }) return EvidenceRejection.HISTORY_NOT_PROVABLE
        val tied = bars.any { item ->
            history(item.key)?.revisions.orEmpty().any { revision ->
                revision.evidence.references.any {
                    it.availableAt == item.event.availableAt && it.receivedAt == item.event.receivedAt &&
                        item.event.ingestPosition.session.value < it.ingestPosition.session.value
                }
            }
        }
        return if (tied) EvidenceRejection.AMBIGUOUS_CROSS_SESSION_ORDER
        else EvidenceRejection.LATE_EVIDENCE_WOULD_REWRITE_COMMITTED
    }
}
