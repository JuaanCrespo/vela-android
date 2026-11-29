package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.SessionAvailability
import com.vela.android.lab.core.marketdataset.ingestion.ValidatedEvidenceWriter

/**
 * Owns at most one active session at a time. Nothing in the application constructs it: no network, service,
 * coroutine or automatic start. Session history is in memory only and is lost on process death, so a live
 * collector must not be activated on top of this class yet.
 *
 * Concurrency contract. [start] holds this collector and its latest session for its whole decision, and every session
 * call holds that session, so no session is admitted between a delivery and the barrier it raises. A write in flight
 * finishes and its outcome is recorded before another thread's call on that session proceeds; nothing cancels it. A call
 * made back from inside it admits no session, processes no other delivery and completes no stop. Locks are taken in the
 * order collector, session, writer, so a writer must not wait inside a call for another thread that calls the collector.
 * All of it holds within this object only: another collector or process is not covered.
 */
class OfflineMarketCollector(
    private val writer: ValidatedEvidenceWriter,
    private val limits: CollectorLimits = CollectorLimits(),
) {
    private val history = mutableListOf<OfflineCollectorSession>()
    /** True while a start asks the writer: a call made back into this collector from there admits nothing. */
    private var admitting = false

    /** Every session of this instance, oldest first. Ended sessions and their failures stay observable. */
    val sessions: List<OfflineCollectorSession> get() = synchronized(this) { history.toList() }

    val state: CollectorState get() = synchronized(this) { history.lastOrNull()?.state ?: CollectorState.IDLE }

    /**
     * Not null once any session of this instance raised a barrier. It outlives that session, and this collector never
     * starts another one: there is no reset, because nothing here can prove a reconciliation.
     */
    val reconciliationBarrier: ReconciliationBarrier?
        get() = synchronized(this) { history.firstNotNullOfOrNull { it.reconciliationBarrier } }

    @Synchronized fun start(request: CollectorSessionRequest, at: MarketTimestamp): CollectorStart {
        val latest = history.lastOrNull() ?: return admit(request, at, null)
        // Only the latest session can still change. Its monitor is held from the first check until the next session
        // exists, so no call on it, from any thread, comes between them. Earlier sessions and their barriers are final.
        return synchronized(latest) { admit(request, at, latest) }
    }

    private fun admit(request: CollectorSessionRequest, at: MarketTimestamp,
        latest: OfflineCollectorSession?): CollectorStart {
        fun refuse(reason: CollectorStartRejection) = CollectorStart.Rejected(reason)
        // First, so that no other condition of the request can answer instead of the barrier.
        if (reconciliationBarrier != null) return refuse(CollectorStartRejection.RECONCILIATION_REQUIRED)
        // A session that ended while a delivery is still in flight is active until that outcome is recorded.
        if (admitting || latest?.settled == false) return refuse(CollectorStartRejection.ACTIVE_SESSION)
        if (history.size >= limits.maxSessions) return refuse(CollectorStartRejection.COLLECTOR_CAPACITY)
        if (request.source != writer.config.source || request.assetClass != writer.config.assetClass) {
            return refuse(CollectorStartRejection.SOURCE_MISMATCH)
        }
        val symbols = request.symbols.toList()
        if (symbols.isEmpty() || symbols.size > MAX_SESSION_SYMBOLS || symbols.distinct().size != symbols.size ||
            !symbols.all(::validSymbol)) {
            return refuse(CollectorStartRejection.INVALID_SCOPE)
        }
        if (history.any { it.request.sessionId == request.sessionId }) return refuse(CollectorStartRejection.SESSION_ID_REUSED)
        admitting = true
        val availability = try { writer.sessionAvailability(request.sessionId) } finally { admitting = false }
        when (availability) {
            SessionAvailability.ALREADY_PERSISTED -> return refuse(CollectorStartRejection.SESSION_ID_ALREADY_PERSISTED)
            SessionAvailability.UNAVAILABLE -> return refuse(CollectorStartRejection.STORAGE_UNAVAILABLE)
            SessionAvailability.RECONCILIATION_REQUIRED -> return refuse(CollectorStartRejection.RECONCILIATION_REQUIRED)
            SessionAvailability.UNUSED -> Unit
        }
        // The committed availability watermark continues across the sessions of this collector.
        val session = OfflineCollectorSession(request.copy(symbols = frozenList(symbols.sorted())), writer, limits, at,
            latest?.committedAvailability)
        history += session
        return CollectorStart.Started(session)
    }

    private fun validSymbol(symbol: String): Boolean = try {
        CanonicalMarketSymbol(symbol); true
    } catch (_: DatasetValidationException) { false }
}
