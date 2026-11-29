package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.DatasetAdapterConfig
import com.vela.android.lab.core.marketdataset.ingestion.DatasetIngestionReason
import com.vela.android.lab.core.marketdataset.ingestion.MinuteBarCanonicalizer
import com.vela.android.lab.core.marketdataset.storage.StoredLineageRow
import com.vela.android.lab.core.marketdataset.storage.StoredRevisionRow
import com.vela.android.lab.core.marketdataset.storage.StoredSeriesKey

/** bars: the full replay, empty when the evidence cannot be canonicalized. verifiable: the longest valid prefix. */
internal class MinuteReplay(val bars: List<CanonicalMarketBar>, val findings: List<IntegrityFinding>,
    val verifiable: List<CanonicalMarketBar>) {
    val failed: Boolean get() = findings.isNotEmpty()
}

/** Semantic judgement of one logical minute, shared by snapshot capture and the dataset sweep. Pure. */
internal object MinuteGroupVerifier {
    /** receipts: bar evidence of one series and event instant. Evidence later than the cutoff is ignored. */
    fun replay(receipts: List<RawMarketEventEnvelope>, cutoff: MarketTimestamp): MinuteReplay {
        val first = receipts.first()
        val canonicalizer = MinuteBarCanonicalizer(DatasetAdapterConfig(first.source, first.instrument.assetClass))
        val result = canonicalizer.canonicalize(receipts, cutoff)
        if (result.quarantine.isEmpty()) return MinuteReplay(result.bars, emptyList(), result.bars)
        val byPosition = receipts.associateBy { it.ingestPosition }
        val findings = result.quarantine.map { issue ->
            finding(reasonFor(issue.reason), issue.receipt?.let(byPosition::get) ?: first)
        }
        // Retreat to before the earliest offending receipt until the remaining evidence replays cleanly.
        var rest = receipts
        var offending = result.quarantine.mapNotNull { it.receipt?.let(byPosition::get)?.availableAt }.minOrNull()
        var verifiable = emptyList<CanonicalMarketBar>()
        while (offending != null) {
            val limit = offending
            rest = rest.filter { it.availableAt < limit }
            if (rest.isEmpty()) break
            val prefix = canonicalizer.canonicalize(rest, cutoff)
            if (prefix.quarantine.isEmpty()) { verifiable = prefix.bars; break }
            val positions = rest.associateBy { it.ingestPosition }
            offending = prefix.quarantine.mapNotNull { it.receipt?.let(positions::get)?.availableAt }.minOrNull()
        }
        return MinuteReplay(emptyList(), findings, verifiable)
    }

    /** Compares one stored revision chain, in revision order, with the replay of its evidence. */
    fun compare(replay: MinuteReplay?, stored: List<StoredRevisionRow>): List<IntegrityFinding> {
        val expected = replay?.verifiable.orEmpty()
        val partial = replay?.failed == true
        val findings = mutableListOf<IntegrityFinding>()
        stored.forEachIndexed { index, row ->
            val reasons = mutableListOf<IntegrityReason>()
            val parent = if (index == 0) null else stored[index - 1]
            if (row.number != index.toLong()) reasons += IntegrityReason.REVISION_CHAIN
            if (row.previousContentFingerprint != parent?.contentFingerprint) reasons += IntegrityReason.PARENT_FINGERPRINT
            if (parent != null && (earlier(row.availableAt, parent.availableAt) || earlier(row.receivedAt, parent.receivedAt))) {
                reasons += IntegrityReason.REVISION_CHAIN
            }
            reasons += lineageProblems(row)
            if (reasons.isEmpty() && row.bar == null) reasons += IntegrityReason.CORRUPT_REVISION
            if (index >= expected.size && partial) reasons += IntegrityReason.UNVERIFIABLE_REVISION
            else if (reasons.isEmpty() && row.bar != expected.getOrNull(index)) reasons += IntegrityReason.UNSUPPORTED_REVISION
            reasons.distinct().forEach { findings += finding(it, row) }
        }
        val newestStored = stored.mapNotNull { it.availableAt }.maxOrNull()
        for (index in stored.size until expected.size) {
            val missing = expected[index]
            val reference = missing.evidence.references.first()
            fun absent(reason: IntegrityReason) = IntegrityFinding(reason, reference.ingestPosition.session.value,
                reference.ingestPosition.sequence.value, missing.revisionIdentity.hex, reference.contentFingerprint.hex,
                reference.instrument.fingerprint.hex, missing.identity.startTime)
            findings += absent(IntegrityReason.MISSING_REVISION)
            if (newestStored == null || missing.availableAt > newestStored) findings += absent(IntegrityReason.DEFERRED_EVIDENCE)
        }
        return findings
    }

    /**
     * Whether the stored chain of a minute still establishes the history replayed from pinned evidence: the replayed
     * revisions are stored unchanged at their positions, and the next stored one exists only because of evidence outside
     * the pinned scope, or is available after the cutoff. Revisions that later writes appended are not judged here.
     */
    fun comparePinned(replay: MinuteReplay, stored: List<StoredRevisionRow>, cutoff: MarketTimestamp,
        pinned: (StoredLineageRow) -> Boolean): List<IntegrityFinding> {
        val findings = compare(replay, stored.take(replay.bars.size))
        val next = stored.getOrNull(replay.bars.size) ?: return findings
        val available = next.availableAt
        val later = next.bar != null && available != null && (available > cutoff || !next.lineage.all(pinned))
        return if (later) findings else findings + finding(IntegrityReason.UNSUPPORTED_REVISION, next)
    }

    private fun earlier(value: MarketTimestamp?, than: MarketTimestamp?) = value != null && than != null && value < than

    private fun lineageProblems(row: StoredRevisionRow): List<IntegrityReason> {
        if (row.lineage.isEmpty() || row.lineageTruncated) return listOf(IntegrityReason.LINEAGE_MISMATCH)
        val reasons = mutableListOf<IntegrityReason>()
        for (reference in row.lineage) {
            val event = reference.receipt?.event
            if (event == null) { reasons += IntegrityReason.LINEAGE_MISMATCH; continue }
            if (reference.contentFingerprint != event.contentFingerprint.hex ||
                reference.parserVersion != event.parserVersion.value.toLong() ||
                reference.schemaVersion != event.schemaVersion.value.toLong()) reasons += IntegrityReason.LINEAGE_MISMATCH
            if (StoredSeriesKey.of(event.instrument, event.source) != row.series) reasons += IntegrityReason.SOURCE_MISMATCH
            val payload = event.payload as? RawMarketPayload.Bar
            if (payload == null || event.eventTime.epochSecond != row.startSecond ||
                event.eventTime.nanoAdjustment.toLong() != row.startNano) {
                reasons += IntegrityReason.LINEAGE_MISMATCH
            } else if (row.values != listOf(payload.open.exact.toString(), payload.high.exact.toString(),
                    payload.low.exact.toString(), payload.close.exact.toString(), payload.volume?.exact?.toString(),
                    payload.tradeCount?.toString(), payload.vwap?.exact?.toString())) {
                reasons += IntegrityReason.VALUES_UNSUPPORTED
            }
        }
        return reasons
    }

    private fun reasonFor(reason: DatasetIngestionReason) = when (reason) {
        DatasetIngestionReason.REVISION_PARENT_UNRESOLVED -> IntegrityReason.ORPHAN_UPDATE
        DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION -> IntegrityReason.CONTRADICTORY_ORIGINAL
        DatasetIngestionReason.AMBIGUOUS_REVISION_ORDER -> IntegrityReason.AMBIGUOUS_ORDER
        DatasetIngestionReason.INVALID_TIMESTAMP -> IntegrityReason.INVALID_BAR_TIME
        DatasetIngestionReason.WRONG_SOURCE -> IntegrityReason.UNSUPPORTED_SOURCE
        DatasetIngestionReason.UNSUPPORTED_VERSION -> IntegrityReason.UNSUPPORTED_VERSION
        DatasetIngestionReason.LIMIT_EXCEEDED -> IntegrityReason.EVIDENCE_CAPACITY
        else -> IntegrityReason.INVALID_BAR_EVIDENCE
    }

    fun finding(reason: IntegrityReason, event: RawMarketEventEnvelope) = IntegrityFinding(reason,
        event.ingestPosition.session.value, event.ingestPosition.sequence.value, null, event.contentFingerprint.hex,
        event.instrument.fingerprint.hex, event.eventTime)

    private fun finding(reason: IntegrityReason, row: StoredRevisionRow): IntegrityFinding {
        val reference = row.lineage.firstOrNull()
        return IntegrityFinding(reason, reference?.sessionId, reference?.sequence,
            row.revisionId.takeIf(FINGERPRINT::matches), row.contentFingerprint?.takeIf(FINGERPRINT::matches),
            row.series.identity()?.first?.fingerprint?.hex, startOf(row))
    }

    private fun startOf(row: StoredRevisionRow): MarketTimestamp? = try {
        row.startSecond?.let { MarketTimestamp(it, (row.startNano ?: 0L).toInt()) }
    } catch (_: DatasetValidationException) { null }

    private val FINGERPRINT = Regex("[0-9a-f]{64}")
}
