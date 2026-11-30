package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.SessionAvailability
import com.vela.android.lab.core.marketdataset.ingestion.ValidatedEvidenceWriter
import com.vela.android.lab.core.marketdataset.quality.QualityReason

/**
 * Owns at most one active session at a time. Nothing in the application constructs it: no network, service,
 * coroutine or automatic start. Session history is in memory only and is lost on process death; the durable collector
 * records its own and is the only one meant to outlive a process.
 *
 * Concurrency contract. A start is decided under this collector's lock, which is never held while the writer or a clock
 * is asked, and no call waits for another call. While one start asks the writer, any other start, including one made
 * from inside that question, is refused as ACTIVE_SESSION. The next session is admitted only when the latest one is
 * settled: ended, with nothing in flight and no completion under way, so that neither its state nor its barrier can
 * change afterwards. Locks are taken in the order collector, session, and neither is held around a writer call, so a
 * writer that calls back, on the same thread or another, cannot deadlock the collector. All of it holds within this
 * object only: another collector or process is not covered.
 *
 * If anything escapes while a start is decided, the collector admits no further session.
 */
class OfflineMarketCollector(
    private val writer: ValidatedEvidenceWriter,
    private val limits: CollectorLimits = CollectorLimits(),
    private val admission: TimeAdmission? = null,
) {
    private val lock = Any()
    private val history = mutableListOf<OfflineCollectorSession>()
    /** True while a start asks the writer or a clock: no other start is admitted meanwhile. */
    private var admitting = false
    private var aborted: ReconciliationBarrier? = null

    /** Every session of this instance, oldest first. Ended sessions and their failures stay observable. */
    val sessions: List<OfflineCollectorSession> get() = synchronized(lock) { history.toList() }

    val state: CollectorState get() = synchronized(lock) { history.lastOrNull()?.state ?: CollectorState.IDLE }

    /**
     * Not null once any session of this instance raised a barrier. It outlives that session, and this collector never
     * starts another one: there is no reset, because nothing here can prove a reconciliation. A delivery still in flight
     * may not have raised its barrier yet, and no session is admitted while it can.
     */
    val reconciliationBarrier: ReconciliationBarrier? get() = synchronized(lock) { barrier() }

    private fun barrier() = history.firstNotNullOfOrNull { it.reconciliationBarrier } ?: aborted

    private class Admission(val latest: OfflineCollectorSession?)

    fun start(request: CollectorSessionRequest, at: MarketTimestamp): CollectorStart {
        // Allocated before anything can fail.
        val abort = ReconciliationBarrier(request.sessionId, QualityReason.PROCESSING_ABORTED)
        var claimed = false
        var done = false
        try {
            val checked = synchronized(lock) {
                refusal(request)?.let { done = true; return CollectorStart.Rejected(it) }
                admitting = true
                claimed = true
                Admission(history.lastOrNull())
            }
            val clock = admission?.let { admission ->
                try { admission.readiness() } catch (_: RuntimeException) { ClockRefusal.TRUSTED_TIME_UNAVAILABLE }
            }
            val availability = if (clock == null) writer.sessionAvailability(request.sessionId) else null
            val result = synchronized(lock) { admit(request, at, checked.latest, availability) }
            done = true
            return result
        } finally {
            if (claimed || !done) synchronized(lock) {
                if (!done && aborted == null) aborted = abort
                if (claimed) admitting = false
            }
        }
    }

    /** Every condition that needs no question to anything outside. */
    private fun refusal(request: CollectorSessionRequest): CollectorStartRejection? {
        val latest = history.lastOrNull()
        // First, so that no other condition of the request can answer instead of the barrier.
        if (barrier() != null) return CollectorStartRejection.RECONCILIATION_REQUIRED
        // A session that ended while a delivery is still in flight is active until that outcome is recorded.
        if (admitting || latest?.settled == false) return CollectorStartRejection.ACTIVE_SESSION
        if (history.size >= limits.maxSessions) return CollectorStartRejection.COLLECTOR_CAPACITY
        if (request.source != writer.config.source || request.assetClass != writer.config.assetClass) {
            return CollectorStartRejection.SOURCE_MISMATCH
        }
        val symbols = request.symbols.toList()
        if (symbols.isEmpty() || symbols.size > MAX_SESSION_SYMBOLS || symbols.distinct().size != symbols.size ||
            !symbols.all(::validSymbol)) {
            return CollectorStartRejection.INVALID_SCOPE
        }
        if (history.any { it.request.sessionId == request.sessionId }) return CollectorStartRejection.SESSION_ID_REUSED
        return null
    }

    private fun admit(request: CollectorSessionRequest, at: MarketTimestamp, latest: OfflineCollectorSession?,
        availability: SessionAvailability?): CollectorStart {
        fun refuse(reason: CollectorStartRejection) = CollectorStart.Rejected(reason)
        if (barrier() != null) return refuse(CollectorStartRejection.RECONCILIATION_REQUIRED)
        // Only this start can have added a session, and a settled one cannot become active again.
        check(history.lastOrNull() === latest && latest?.settled != false)
        when (availability) {
            null -> return refuse(CollectorStartRejection.CLOCK_UNAVAILABLE)
            SessionAvailability.ALREADY_PERSISTED -> return refuse(CollectorStartRejection.SESSION_ID_ALREADY_PERSISTED)
            SessionAvailability.UNAVAILABLE -> return refuse(CollectorStartRejection.STORAGE_UNAVAILABLE)
            SessionAvailability.RECONCILIATION_REQUIRED -> return refuse(CollectorStartRejection.RECONCILIATION_REQUIRED)
            SessionAvailability.UNUSED -> Unit
        }
        // The committed availability watermark continues across the sessions of this collector.
        val session = OfflineCollectorSession(request.copy(symbols = frozenList(request.symbols.sorted())), writer, limits,
            at, latest?.committedAvailability, admission)
        history += session
        return CollectorStart.Started(session)
    }

    private fun validSymbol(symbol: String): Boolean = try {
        CanonicalMarketSymbol(symbol); true
    } catch (_: DatasetValidationException) { false }
}
