package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * Inclusive calendar dates read as UTC days: from from-00:00:00Z up to, not including, the day after to. The device
 * time zone is never consulted and no market calendar is assumed.
 */
data class MarketHistoryPeriod(val from: LocalDate, val to: LocalDate) {
    init { require(problemOf(from, to) == null) }
    val eventTimeRange: MarketTimeRange get() = MarketTimeRange(startOfUtcDay(from), startOfUtcDay(to.plusDays(1)))

    companion object {
        val FIRST_DATE: LocalDate = LocalDate.of(2000, 1, 1)
        val LAST_DATE: LocalDate = LocalDate.of(2099, 12, 31)
        const val MAX_DAYS = 366L

        internal fun problemOf(from: LocalDate, to: LocalDate): MarketHistoryDateProblem? = when {
            from < FIRST_DATE || from > LAST_DATE || to < FIRST_DATE || to > LAST_DATE -> MarketHistoryDateProblem.OUT_OF_BOUNDS
            from > to -> MarketHistoryDateProblem.START_AFTER_END
            to.toEpochDay() - from.toEpochDay() + 1 > MAX_DAYS -> MarketHistoryDateProblem.TOO_LONG
            else -> null
        }

        private fun startOfUtcDay(date: LocalDate) = MarketTimestamp(Math.multiplyExact(date.toEpochDay(), 86_400L), 0)
    }
}

enum class MarketHistoryDateProblem {
    MISSING_START, MISSING_END, INVALID_START, INVALID_END, OUT_OF_BOUNDS, START_AFTER_END, TOO_LONG,
}

sealed class MarketHistoryDates {
    data class Valid(val period: MarketHistoryPeriod) : MarketHistoryDates()
    data class Invalid(val problem: MarketHistoryDateProblem) : MarketHistoryDates()

    companion object {
        private val SHAPE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

        /** Strict AAAA-MM-DD. Impossible dates are rejected, never rolled over. */
        fun parse(from: String, to: String): MarketHistoryDates {
            if (from.isBlank()) return Invalid(MarketHistoryDateProblem.MISSING_START)
            if (to.isBlank()) return Invalid(MarketHistoryDateProblem.MISSING_END)
            val start = date(from) ?: return Invalid(MarketHistoryDateProblem.INVALID_START)
            val end = date(to) ?: return Invalid(MarketHistoryDateProblem.INVALID_END)
            MarketHistoryPeriod.problemOf(start, end)?.let { return Invalid(it) }
            return Valid(MarketHistoryPeriod(start, end))
        }

        private fun date(text: String): LocalDate? = if (!SHAPE.matches(text)) null else
            try { LocalDate.parse(text) } catch (_: DateTimeParseException) { null }
    }
}

/** available: first and last bar start committed for the source when asked; not part of a snapshot. */
sealed class MarketHistoryOutcome {
    abstract val period: MarketHistoryPeriod
    abstract val available: HistorySpan?

    /** The read did not happen. Nothing is known about the period. */
    data class Failed(override val period: MarketHistoryPeriod, override val available: HistorySpan? = null) : MarketHistoryOutcome()
    /** The period holds more than can be verified in one read, so it was not evaluated. */
    data class TooLarge(override val period: MarketHistoryPeriod, override val available: HistorySpan?) : MarketHistoryOutcome()
    data class NoData(override val period: MarketHistoryPeriod, override val available: HistorySpan?) : MarketHistoryOutcome()
    /** Stored information contradicts itself; no history is presented as reliable. */
    data class Inconsistent(override val period: MarketHistoryPeriod, override val available: HistorySpan?,
        val findings: Long) : MarketHistoryOutcome()
    /**
     * A verified read. records counts minutes with a bar. Missing minutes are counted only between the first and last
     * record of each instrument; why they are missing is unknown.
     */
    data class Observed(override val period: MarketHistoryPeriod, override val available: HistorySpan?, val records: Long,
        val instruments: Int, val missingRanges: Long, val missingMinutes: Long, val realProviderCandidate: Boolean) :
        MarketHistoryOutcome()
}

object MarketHistorySummaries {
    /** A bounded read-only query: captures one snapshot of the period for one source and summarizes it. */
    fun query(repository: MarketHistoryRepository, source: MarketSourceIdentity, period: MarketHistoryPeriod,
        availabilityCutoff: MarketTimestamp, qualityPolicyVersion: QualityPolicyVersion): MarketHistoryOutcome {
        val available = when (val range = repository.storedRange(source)) {
            is HistoryResult.Complete -> range.value
            is HistoryResult.Unavailable -> if (range.reason in NOTHING_STORED) null else return MarketHistoryOutcome.Failed(period)
            is HistoryResult.IntegrityFailure -> return MarketHistoryOutcome.Inconsistent(period, null, range.totalFindings)
            // A dataset too large to verify is not made reviewable by a shorter period: nothing is known about it.
            is HistoryResult.CapacityExceeded -> return if (range.capacity == HistoryCapacity.VERIFIED_ROWS)
                MarketHistoryOutcome.Failed(period) else MarketHistoryOutcome.TooLarge(period, null)
            else -> return MarketHistoryOutcome.Failed(period)
        }
        val request = SnapshotRequest(setOf(source), null, period.eventTimeRange, availabilityCutoff, qualityPolicyVersion,
            DatasetSchemaVersion(1), ParserVersion(1), CanonicalizationVersion(1))
        return when (val captured = repository.capture(request)) {
            is HistoryResult.Complete -> summarize(captured.value, period, available)
            is HistoryResult.Unavailable -> if (captured.reason in NOTHING_STORED) MarketHistoryOutcome.NoData(period, available)
                else MarketHistoryOutcome.Failed(period, available)
            is HistoryResult.IntegrityFailure -> MarketHistoryOutcome.Inconsistent(period, available, captured.totalFindings)
            is HistoryResult.CapacityExceeded -> if (captured.capacity == HistoryCapacity.VERIFIED_ROWS)
                MarketHistoryOutcome.Failed(period, available) else MarketHistoryOutcome.TooLarge(period, available)
            else -> MarketHistoryOutcome.Failed(period, available)
        }
    }

    /** Pure: the same snapshot and arguments always give the same summary. */
    fun summarize(history: SnapshotHistory, period: MarketHistoryPeriod, available: HistorySpan?): MarketHistoryOutcome {
        val range = period.eventTimeRange
        val series = history.bars.filter { it.identity.startTime in range }
            .groupBy { it.identity.instrument to it.identity.source }
            .mapValues { entry -> entry.value.map { it.identity.startTime }.distinct().sorted() }
        if (series.isEmpty()) return MarketHistoryOutcome.NoData(period, available)
        var records = 0L
        var ranges = 0L
        var minutes = 0L
        for (starts in series.values) {
            records += starts.size
            for ((previous, next) in starts.zipWithNext()) {
                val missing = (next.epochSecond - previous.epochSecond) / BarInterval.ONE_MINUTE.seconds - 1
                if (missing > 0) { ranges++; minutes += missing }
            }
        }
        return MarketHistoryOutcome.Observed(period, available, records, series.size, ranges, minutes,
            history.sourceEligibility == SourceEligibility.REAL_PROVIDER_CANDIDATE)
    }

    private val NOTHING_STORED = setOf(HistoryUnavailableReason.EMPTY_DATASET, HistoryUnavailableReason.NO_COMMITTED_EVIDENCE,
        HistoryUnavailableReason.NO_MATCHING_EVIDENCE)
}
