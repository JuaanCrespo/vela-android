package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*

/** Elapsed nanoseconds from an arbitrary origin. Never a wall clock: it only moves forward. */
fun interface ElapsedClock { fun elapsedNanos(): Long }

/** One reading of a time source that the application does not set, and when it was taken on the elapsed clock. */
data class TrustedTimeSample(val at: MarketTimestamp, val takenAtElapsedNanos: Long, val uncertaintyNanos: Long)

/** null: no trusted time is available. Nothing in the dataset obtains one, and no implementation ships. */
fun interface TrustedTimeSource { fun latestSample(): TrustedTimeSample? }

/**
 * How far declared and event times may lie from trusted time. Every value is a decision of whoever configures it: there
 * are no defaults, and no production values have been approved.
 */
data class ClockAdmissionPolicy(
    val version: Int,
    /** Receipt time and availability may be at most this far ahead of trusted time. */
    val maxDeclaredAheadNanos: Long,
    /** A receipt time offered now may be at most this far behind trusted time. */
    val maxReceiptBehindNanos: Long,
    /** A market event time may be at most this far ahead. Older event times are ordinary data and are not judged. */
    val maxEventAheadNanos: Long,
    /** A sample older than this on the elapsed clock admits nothing. */
    val maxSampleAgeNanos: Long,
    /** A sample less certain than this admits nothing. */
    val maxUncertaintyNanos: Long,
) {
    init {
        require(version > 0 && maxDeclaredAheadNanos in 0..MAX_NANOS && maxReceiptBehindNanos in 0..MAX_NANOS &&
            maxEventAheadNanos in 0..MAX_NANOS && maxSampleAgeNanos in 1..MAX_NANOS && maxUncertaintyNanos in 0..MAX_NANOS)
    }

    companion object {
        /** One day. A wider tolerance would not be a time check. */
        const val MAX_NANOS = 86_400_000_000_000L
    }
}

enum class ClockRefusal {
    TRUSTED_TIME_UNAVAILABLE, TRUSTED_TIME_STALE, TRUSTED_TIME_UNCERTAIN,
    /** The elapsed clock went backwards, or a sample claims to be taken later than now: nothing can be dated. */
    ELAPSED_CLOCK_REGRESSION,
    RECEIPT_IN_FUTURE, RECEIPT_TOO_OLD, AVAILABILITY_IN_FUTURE, EVENT_IN_FUTURE,
}

/**
 * Judges declared and event times against trusted time plus the time elapsed since it was read. It only accepts or
 * refuses: no time is clamped, replaced or rewritten, and the device wall clock is never consulted.
 *
 * Trusted time is only as good as its [TrustedTimeSource].
 */
class TimeAdmission(val policy: ClockAdmissionPolicy, private val source: TrustedTimeSource,
    private val elapsed: ElapsedClock) {
    private var highest = Long.MIN_VALUE

    private class Now(val at: MarketTimestamp, val uncertaintyNanos: Long)

    /** The current trusted time, or why there is none. The calls to the injected clocks hold no lock. */
    private fun now(): Pair<Now?, ClockRefusal?> {
        val sample = source.latestSample() ?: return null to ClockRefusal.TRUSTED_TIME_UNAVAILABLE
        // Only a reading below one completed before this one began is a regression: two threads may finish out of order.
        val floor = synchronized(this) { highest }
        val reading = elapsed.elapsedNanos()
        val regressed = reading < floor
        if (!regressed) synchronized(this) { highest = maxOf(highest, reading) }
        val age = reading - sample.takenAtElapsedNanos
        return when {
            regressed || age < 0 -> null to ClockRefusal.ELAPSED_CLOCK_REGRESSION
            age > policy.maxSampleAgeNanos -> null to ClockRefusal.TRUSTED_TIME_STALE
            sample.uncertaintyNanos < 0 || sample.uncertaintyNanos > policy.maxUncertaintyNanos ->
                null to ClockRefusal.TRUSTED_TIME_UNCERTAIN
            else -> Now(shifted(sample.at, age), sample.uncertaintyNanos) to null
        }
    }

    /** null: trusted time is usable now. */
    fun readiness(): ClockRefusal? = now().second

    /** A delivery as it arrives: its receipt time must be recent and neither declared time may lie in the future. */
    fun judgeArrival(receivedAt: MarketTimestamp, availableAt: MarketTimestamp): ClockRefusal? {
        val (now, refusal) = now()
        if (now == null) return refusal
        return ahead(now, receivedAt, availableAt)
            ?: if (receivedAt < shifted(now.at, -(now.uncertaintyNanos + policy.maxReceiptBehindNanos)))
                ClockRefusal.RECEIPT_TOO_OLD else null
    }

    /**
     * Evidence about to be stored: nothing may lie in the future. Waiting in a queue makes a receipt older, so its age
     * is not judged again here.
     */
    fun judgeEvidence(receivedAt: MarketTimestamp, availableAt: MarketTimestamp,
        eventTimes: Collection<MarketTimestamp>): ClockRefusal? = moment().judgeEvidence(receivedAt, availableAt, eventTimes)

    /**
     * Trusted time read once. Evidence judged against it calls no clock, so a writer can judge inside a transaction
     * without calling anything outside while it holds one. An earlier reading only judges the future more strictly.
     */
    internal fun moment(): Moment {
        val (now, refusal) = now()
        return Moment(now, refusal)
    }

    internal inner class Moment internal constructor(private val read: Any?, private val refusal: ClockRefusal?) {
        fun judgeEvidence(receivedAt: MarketTimestamp, availableAt: MarketTimestamp,
            eventTimes: Collection<MarketTimestamp>): ClockRefusal? {
            val now = read as Now? ?: return refusal
            ahead(now, receivedAt, availableAt)?.let { return it }
            val bound = shifted(now.at, now.uncertaintyNanos + policy.maxEventAheadNanos)
            return if (eventTimes.any { it > bound }) ClockRefusal.EVENT_IN_FUTURE else null
        }
    }

    private fun ahead(now: Now, receivedAt: MarketTimestamp, availableAt: MarketTimestamp): ClockRefusal? {
        val bound = shifted(now.at, now.uncertaintyNanos + policy.maxDeclaredAheadNanos)
        return when {
            receivedAt > bound -> ClockRefusal.RECEIPT_IN_FUTURE
            availableAt > bound -> ClockRefusal.AVAILABILITY_IN_FUTURE
            else -> null
        }
    }

    /** A bound for comparison only, saturating at the ends of the timestamp range. */
    private fun shifted(time: MarketTimestamp, nanos: Long): MarketTimestamp {
        val total = time.nanoAdjustment + Math.floorMod(nanos, SECOND)
        val seconds = Math.floorDiv(nanos, SECOND) + total / SECOND
        val target = time.epochSecond + seconds
        val range = java.time.Instant.MIN.epochSecond..java.time.Instant.MAX.epochSecond
        return when {
            target < range.first -> MarketTimestamp(range.first, 0)
            target > range.last -> MarketTimestamp(range.last, (SECOND - 1).toInt())
            else -> MarketTimestamp(target, (total % SECOND).toInt())
        }
    }

    private companion object { const val SECOND = 1_000_000_000L }
}
