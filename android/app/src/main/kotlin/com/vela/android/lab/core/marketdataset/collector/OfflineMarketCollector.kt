package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.SessionAvailability
import com.vela.android.lab.core.marketdataset.ingestion.ValidatedEvidenceWriter

/**
 * Owns at most one active session at a time. Nothing in the application constructs it: no network, service,
 * coroutine or automatic start. Session history is in memory only and is lost on process death, so a live
 * collector must not be activated on top of this class yet.
 */
class OfflineMarketCollector(
    private val writer: ValidatedEvidenceWriter,
    private val limits: CollectorLimits = CollectorLimits(),
) {
    private val history = mutableListOf<OfflineCollectorSession>()

    /** Every session of this instance, oldest first. Ended sessions and their failures stay observable. */
    val sessions: List<OfflineCollectorSession> get() = synchronized(this) { history.toList() }

    val state: CollectorState get() = synchronized(this) { history.lastOrNull()?.state ?: CollectorState.IDLE }

    @Synchronized fun start(request: CollectorSessionRequest, at: MarketTimestamp): CollectorStart {
        fun refuse(reason: CollectorStartRejection) = CollectorStart.Rejected(reason)
        if (history.lastOrNull()?.state?.terminal == false) return refuse(CollectorStartRejection.ACTIVE_SESSION)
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
        when (writer.sessionAvailability(request.sessionId)) {
            SessionAvailability.ALREADY_PERSISTED -> return refuse(CollectorStartRejection.SESSION_ID_ALREADY_PERSISTED)
            SessionAvailability.UNAVAILABLE -> return refuse(CollectorStartRejection.STORAGE_UNAVAILABLE)
            SessionAvailability.UNUSED -> Unit
        }
        val session = OfflineCollectorSession(request.copy(symbols = frozenList(symbols.sorted())), writer, limits, at)
        history += session
        return CollectorStart.Started(session)
    }

    private fun validSymbol(symbol: String): Boolean = try {
        CanonicalMarketSymbol(symbol); true
    } catch (_: DatasetValidationException) { false }
}
