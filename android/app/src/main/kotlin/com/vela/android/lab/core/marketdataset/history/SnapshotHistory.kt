package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*

/** Whether the sources could ever feed real market learning. Neither value grants training or trading. */
enum class SourceEligibility { REAL_PROVIDER_CANDIDATE, EXCLUDED_FROM_REAL_LEARNING }

/**
 * One verified snapshot held in memory, with point-in-time reads. Positions are availability instants: a record is
 * visible when availableAt <= position, whatever its event time. Every answer is derived from the evidence visible at
 * the asked position, so an answer never reveals that something arrives later. Positions after the snapshot cutoff
 * see exactly what the cutoff sees.
 */
class SnapshotHistory internal constructor(val snapshot: MarketSnapshot, evidence: List<RawMarketEventEnvelope>,
    bars: List<CanonicalMarketBar>, nativeEvidence: Boolean = true,
    /**
     * Operations the trusted history gained between the state the snapshot was captured from and the state it was read
     * in: 0 means it is the current state, more means it is an earlier one that later writes extended. null for a
     * dataset without a trusted reference.
     */
    val appendedSince: Long? = null) {

    /** Pinned raw evidence in replay order: availability, receipt time, session, sequence. */
    val evidence: List<RawMarketEventEnvelope> = frozenList(evidence.sortedWith(compareBy({ it.availableAt },
        { it.receivedAt }, { it.ingestPosition.session.value }, { it.ingestPosition.sequence.value })))

    /** Canonical revisions at the snapshot cutoff, for bars wholly inside the event range. */
    val bars: List<CanonicalMarketBar> = frozenList(bars.sortedWith(BAR_ORDER))

    /** Every answer of this object comes from the content its two digests name. */
    val guarantee: ReadGuarantee get() = ReadGuarantee.VERIFIED_SNAPSHOT

    /** Evidence imported from another dataset is excluded whatever its source claims. */
    val sourceEligibility: SourceEligibility =
        if (nativeEvidence && this.evidence.all { DatasetSourcePolicy.isCandidate(it.instrument, it.source) })
            SourceEligibility.REAL_PROVIDER_CANDIDATE else SourceEligibility.EXCLUDED_FROM_REAL_LEARNING

    /** This phase grants no training authorization to any snapshot. */
    val trainingAuthorized: Boolean get() = false

    /** An index of the pinned evidence by minute. It holds raw receipts only, never derived state. */
    private val minutes = minutesOf(this.evidence).values.toList()

    private val cutoff get() = snapshot.spec.availabilityCutoff

    internal fun visibleCount(position: MarketTimestamp): Int =
        -evidence.binarySearch { if (it.availableAt <= position) -1 else 1 } - 1

    /** Raw evidence visible at the position, in replay order. */
    fun evidenceAsOf(position: MarketTimestamp, cursor: HistoryCursor? = null,
        limit: Int = MAX_PAGE): HistoryResult<HistoryPage<RawMarketEventEnvelope>> {
        val query = key("evidence", position.canonicalText())
        val start = if (cursor == null) 0 else (cursor as? HistoryCursor.Offset)?.takeIf { it.query == query }?.next
            ?: return invalid()
        if (limit !in 1..MAX_PAGE) return invalid()
        val visible = visibleCount(position)
        val end = minOf(visible, start + limit)
        val page = HistoryPage(evidence.subList(minOf(start, end), end))
        return if (end < visible) HistoryResult.Partial(page, HistoryCursor.Offset(query, end)) else HistoryResult.Complete(page)
    }

    /** Every canonical revision known at the position, reconstructed from the visible evidence only. */
    fun revisionsAsOf(position: MarketTimestamp): List<CanonicalMarketBar> =
        frozenList(minutes.flatMap { replayAt(it, position) }.sortedWith(BAR_ORDER))

    /** The revisions of the minute starting at minuteStart that are known at the position, oldest first. */
    fun minuteAsOf(instrument: MarketInstrumentIdentity, source: MarketSourceIdentity, minuteStart: MarketTimestamp,
        position: MarketTimestamp): HistoryResult<List<CanonicalMarketBar>> {
        if (!covers(instrument, source) || minuteStart !in snapshot.spec.eventTimeRange) return outOfScope()
        val receipts = minutes.firstOrNull {
            val head = it.first(); head.instrument == instrument && head.source == source && head.eventTime == minuteStart
        } ?: return HistoryResult.Complete(emptyList())
        return HistoryResult.Complete(replayAt(receipts, position))
    }

    /**
     * The bar of the minute containing eventTime as it was known at the position: its latest visible revision.
     * null means nothing is visible, and is the same answer whether or not evidence arrives later.
     */
    fun barAsOf(instrument: MarketInstrumentIdentity, source: MarketSourceIdentity, eventTime: MarketTimestamp,
        position: MarketTimestamp): HistoryResult<CanonicalMarketBar?> {
        if (eventTime !in snapshot.spec.eventTimeRange) return outOfScope()
        val seconds = BarInterval.ONE_MINUTE.seconds
        val start = MarketTimestamp(Math.floorDiv(eventTime.epochSecond, seconds) * seconds, 0)
        if (start !in snapshot.spec.eventTimeRange) return if (covers(instrument, source)) HistoryResult.Complete(null) else outOfScope()
        return when (val minute = minuteAsOf(instrument, source, start, position)) {
            is HistoryResult.Complete -> HistoryResult.Complete(minute.value.lastOrNull())
            else -> outOfScope()
        }
    }

    /** One bar per minute (latest visible revision) for minutes starting inside the half open range. */
    fun seriesAsOf(instrument: MarketInstrumentIdentity, source: MarketSourceIdentity, range: MarketTimeRange,
        position: MarketTimestamp, cursor: HistoryCursor? = null,
        limit: Int = MAX_PAGE): HistoryResult<HistoryPage<CanonicalMarketBar>> {
        if (!covers(instrument, source)) return outOfScope()
        val query = key("series", instrument.canonicalText(), source.canonicalText(), range.canonicalText(), position.canonicalText())
        val after = if (cursor == null) null else (cursor as? HistoryCursor.Series)?.takeIf { it.query == query }?.afterStart
            ?: return invalid()
        if (limit !in 1..MAX_PAGE) return invalid()
        val found = ArrayList<CanonicalMarketBar>()
        for (receipts in minutes) {
            val head = receipts.first()
            if (head.instrument != instrument || head.source != source || head.eventTime !in range ||
                (after != null && head.eventTime <= after)) continue
            // One extra visible bar decides whether more remain; minutes without visible evidence never count.
            replayAt(receipts, position).lastOrNull()?.let { found += it }
            if (found.size > limit) break
        }
        return if (found.size <= limit) HistoryResult.Complete(HistoryPage(found))
        else HistoryResult.Partial(HistoryPage(found.take(limit)), HistoryCursor.Series(query, found[limit - 1].identity.startTime))
    }

    /** First and last bar start known at the position, or null when no bar is visible. */
    fun availableAsOf(position: MarketTimestamp): HistorySpan? {
        val starts = revisionsAsOf(position).map { it.identity.startTime }
        return if (starts.isEmpty()) null else HistorySpan(starts.min(), starts.max())
    }

    fun replayClock(origin: MarketTimestamp): MarketReplayClock = MarketReplayClock(this, origin)

    private fun replayAt(receipts: List<RawMarketEventEnvelope>, position: MarketTimestamp): List<CanonicalMarketBar> {
        val effective = minOf(position, cutoff)
        val visible = receipts.filter { it.availableAt <= effective }
        if (visible.isEmpty()) return emptyList()
        val replay = MinuteGroupVerifier.replay(visible, effective)
        // Capture verified the whole minute, and every availability prefix of a valid minute is valid.
        check(!replay.failed) { "Verified evidence no longer replays" }
        return replay.bars.filter { contained(snapshot.spec, it) }
    }

    private fun covers(instrument: MarketInstrumentIdentity, source: MarketSourceIdentity) =
        instrument in snapshot.spec.scope.instruments && source in snapshot.spec.scope.sources &&
            instrument.provider == source.provider && instrument.feed == source.feed

    private fun key(vararg parts: String) = record("history-page-v1", snapshot.manifestFingerprint.hex, *parts)
    private fun invalid() = HistoryResult.Unavailable(HistoryUnavailableReason.INVALID_REQUEST)
    private fun outOfScope() = HistoryResult.Unavailable(HistoryUnavailableReason.OUT_OF_SNAPSHOT_SCOPE)

    companion object { const val MAX_PAGE = 500 }
}
