package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*

enum class ReplayRefusal { BACKWARDS_REQUIRES_SEEK, NON_POSITIVE_INTERVAL, TIME_OVERFLOW }

sealed class ReplayMove {
    /** newlyVisible: evidence that became visible moving forward, in replay order. Empty when moving back. */
    data class Moved(val from: MarketTimestamp, val to: MarketTimestamp, val newlyVisible: List<RawMarketEventEnvelope>) : ReplayMove()
    /** The position did not change. */
    data class Refused(val reason: ReplayRefusal) : ReplayMove()
}

/** Everything known at one position, and nothing learned after it. */
data class ReplayState(
    val position: MarketTimestamp,
    /** The position is later than the snapshot cutoff; the snapshot holds nothing beyond the cutoff. */
    val beyondSnapshotCutoff: Boolean,
    val evidence: List<RawMarketEventEnvelope>,
    /** Every revision known at the position. */
    val revisions: List<CanonicalMarketBar>,
    /** The latest known revision of each minute. */
    val bars: List<CanonicalMarketBar>,
)

/**
 * Deterministic offline replay position over one verified snapshot. There is no timer, thread, device or network
 * clock: the caller moves it. It stores only the position, and each state is rebuilt from the pinned evidence visible
 * there, so seeking back cannot retain anything learned later.
 */
class MarketReplayClock internal constructor(private val history: SnapshotHistory, val origin: MarketTimestamp) {
    private var current = origin

    val position: MarketTimestamp get() = synchronized(this) { current }

    /** Moves forward or stays. Going back must be asked for explicitly with [seek]. */
    @Synchronized fun advanceTo(target: MarketTimestamp): ReplayMove =
        if (target < current) ReplayMove.Refused(ReplayRefusal.BACKWARDS_REQUIRES_SEEK) else move(target)

    @Synchronized fun advanceBy(seconds: Long, nanos: Int = 0): ReplayMove {
        if (seconds < 0 || nanos !in 0..999_999_999 || (seconds == 0L && nanos == 0)) {
            return ReplayMove.Refused(ReplayRefusal.NON_POSITIVE_INTERVAL)
        }
        val total = current.nanoAdjustment.toLong() + nanos
        val target = try {
            val second = Math.addExact(Math.addExact(current.epochSecond, seconds), total / 1_000_000_000L)
            MarketTimestamp(second, (total % 1_000_000_000L).toInt())
        } catch (_: ArithmeticException) { return ReplayMove.Refused(ReplayRefusal.TIME_OVERFLOW) }
        catch (_: DatasetValidationException) { return ReplayMove.Refused(ReplayRefusal.TIME_OVERFLOW) }
        return move(target)
    }

    @Synchronized fun seek(target: MarketTimestamp): ReplayMove = move(target)

    @Synchronized fun restart(): ReplayMove = move(origin)

    @Synchronized fun state(): ReplayState {
        val revisions = history.revisionsAsOf(current)
        // Revisions are ordered by minute and revision number, so the last of each minute is its latest.
        val bars = revisions.groupBy { it.identity }.values.map { it.last() }
        return ReplayState(current, current > history.snapshot.spec.availabilityCutoff,
            frozenList(history.evidence.subList(0, history.visibleCount(current))), revisions, frozenList(bars))
    }

    private fun move(target: MarketTimestamp): ReplayMove {
        val from = current
        current = target
        val start = history.visibleCount(from)
        val end = history.visibleCount(target)
        return ReplayMove.Moved(from, target, if (end > start) frozenList(history.evidence.subList(start, end)) else emptyList())
    }
}
