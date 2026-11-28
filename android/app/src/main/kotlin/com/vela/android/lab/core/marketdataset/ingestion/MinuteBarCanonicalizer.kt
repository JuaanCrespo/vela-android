package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*

class DatasetCanonicalResult(bars: List<CanonicalMarketBar>, quarantine: List<DatasetIngestionDiagnostic>, val deferred: Int) {
    val bars: List<CanonicalMarketBar> = frozenList(bars)
    val quarantine: List<DatasetIngestionDiagnostic> = frozenList(quarantine)
}

/** Pure complete-prefix replay. Transport list order has no authority; explicit receipt clocks do. */
class MinuteBarCanonicalizer(private val config: DatasetAdapterConfig) {
    fun canonicalize(evidence: List<RawMarketEventEnvelope>, cutoff: MarketTimestamp): DatasetCanonicalResult {
        val issues = mutableListOf<DatasetIngestionDiagnostic>()
        fun issue(reason: DatasetIngestionReason, event: RawMarketEventEnvelope?) {
            issues += DatasetIngestionDiagnostic(reason, event?.contentFingerprint ?: safeFrameFingerprint("canonical-input"),
                null, event?.ingestPosition, config.parserVersion, config.source)
        }
        if (evidence.size > MAX_CANONICAL_EVIDENCE) {
            issue(DatasetIngestionReason.LIMIT_EXCEEDED, null); return DatasetCanonicalResult(emptyList(), issues, 0)
        }
        if (!supportedSource(config)) issue(DatasetIngestionReason.WRONG_SOURCE, null)
        if (config.canonicalizationVersion.value != 1 || config.parserVersion.value != 1 || config.schemaVersion.value != 1)
            issue(DatasetIngestionReason.UNSUPPORTED_VERSION, null)
        val visible = evidence.filter { it.availableAt <= cutoff }
        for (event in visible) {
            if (event.source != config.source || event.instrument.assetClass != config.assetClass) issue(DatasetIngestionReason.WRONG_SOURCE, event)
            if (event.parserVersion != config.parserVersion || event.schemaVersion != config.schemaVersion) issue(DatasetIngestionReason.UNSUPPORTED_VERSION, event)
        }
        val ordered = visible.sortedWith(compareBy<RawMarketEventEnvelope>({ it.availableAt }, { it.receivedAt },
            { it.ingestPosition.session.value }, { it.ingestPosition.sequence.value }, { it.contentFingerprint.hex }))
        for (receipts in ordered.groupBy { it.ingestPosition }.values) {
            if (receipts.distinct().size > 1) issue(DatasetIngestionReason.RECEIPT_CONTRADICTION, receipts.first())
        }
        for (events in ordered.filter { it.providerEventId != null }.groupBy { it.eventIdentity }.values) {
            if (events.map { it.contentFingerprint }.distinct().size > 1) issue(DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION, events.first())
        }
        if (issues.isNotEmpty()) return DatasetCanonicalResult(emptyList(), issues, evidence.size - visible.size)
        val bars = mutableListOf<CanonicalMarketBar>()
        val barEvents = ordered.distinct().filter { it.payload is RawMarketPayload.Bar }
        val validEvents = barEvents.filter {
            if (!BarInterval.ONE_MINUTE.isBoundary(it.eventTime)) {
                issue(DatasetIngestionReason.INVALID_TIMESTAMP, it); false
            } else true
        }
        for (group in validEvents.groupBy { LogicalBarIdentity(it.instrument, it.source, BarInterval.ONE_MINUTE, it.eventTime) }
            .entries.sortedBy { it.key.canonicalText() }) {
            var previous: CanonicalMarketBar? = null
            var previousPayload: List<Any?>? = null
            // Different contents at the same availability have no provider revision order in V1.
            if (group.value.groupBy { it.availableAt }.values.any { sameTime -> sameTime.map(::values).distinct().size > 1 }) {
                issue(DatasetIngestionReason.AMBIGUOUS_REVISION_ORDER, group.value.first()); continue
            }
            for (event in group.value) {
                val payload = event.payload as RawMarketPayload.Bar
                val semanticValues = values(event)
                if (semanticValues == previousPayload) continue // All raw receipts still go to storage.
                val prior = previous
                if (prior == null && event.eventType != RawMarketEventType.BAR) {
                    issue(DatasetIngestionReason.REVISION_PARENT_UNRESOLVED, event); break
                }
                if (prior != null && event.eventType != RawMarketEventType.BAR_UPDATE) {
                    issue(DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION, event); break
                }
                if (prior != null && (event.receivedAt < prior.receivedAt || event.availableAt <= prior.availableAt)) {
                    issue(DatasetIngestionReason.AMBIGUOUS_REVISION_ORDER, event); break
                }
                val bar = try {
                    CanonicalMarketBar(group.key, event.eventTime.plusSeconds(60), event.receivedAt, event.availableAt,
                        payload.open.exact, payload.high.exact, payload.low.exact, payload.close.exact, payload.volume?.exact,
                        payload.tradeCount, payload.vwap?.exact, if (prior == null) BarFinality.PROVISIONAL else BarFinality.REVISED,
                        BarRevision(prior?.revision?.number?.plus(1) ?: 0, prior?.contentFingerprint), config.schemaVersion,
                        config.canonicalizationVersion, BarEvidence(listOf(event.reference()),
                            if (prior == null) listOf(BarQualityFlag.UNKNOWN) else listOf(BarQualityFlag.UNKNOWN, BarQualityFlag.LATE)))
                } catch (_: DatasetValidationException) {
                    issue(DatasetIngestionReason.INVALID_FIELD, event); break
                }
                bars += bar; previous = bar; previousPayload = semanticValues
            }
        }
        // Never return a partially trustworthy canonical prefix alongside a rejected group.
        return DatasetCanonicalResult(if (issues.isEmpty()) bars else emptyList(), issues, evidence.size - visible.size)
    }

    private fun values(event: RawMarketEventEnvelope): List<Any?> {
        val bar = event.payload as RawMarketPayload.Bar
        return listOf(bar.open.exact, bar.high.exact, bar.low.exact, bar.close.exact, bar.volume?.exact, bar.tradeCount, bar.vwap?.exact)
    }
}
