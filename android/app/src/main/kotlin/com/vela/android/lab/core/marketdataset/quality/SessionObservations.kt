package com.vela.android.lab.core.marketdataset.quality

import com.vela.android.lab.core.marketdataset.domain.*

/** Input of the evaluator: bounded, payload-free records produced by a collector session. */
enum class ObservedDisposition { PENDING, COMMITTED, CONTROL, REJECTED }

enum class ObservedEvidenceKind { NEW_BAR, BAR_CORRECTION, DUPLICATE_BAR, NON_BAR }

data class ObservedReceipt(val sequence: Long, val symbol: String, val kind: ObservedEvidenceKind,
    val eventTime: MarketTimestamp, val availableAt: MarketTimestamp, val outOfOrder: Boolean = false)

/** A minute a rejected frame was about. Present only when the frame could be read that far. */
data class ObservedBarSlot(val symbol: String, val startTime: MarketTimestamp)

/**
 * observedAt is when the input became available. decidedAt is later only for input discarded by a subsequent
 * termination: at cutoffs in between, that input was still pending.
 */
data class ObservedFrame(val observedAt: MarketTimestamp, val disposition: ObservedDisposition,
    val reason: QualityReason? = null, val receipts: List<ObservedReceipt> = emptyList(),
    val rejectedBars: List<ObservedBarSlot> = emptyList(), val clockRegression: Boolean = false,
    val decidedAt: MarketTimestamp = observedAt)

enum class ObservedSignalKind { CONNECTION_LOST, CONNECTION_RECOVERED, PROVIDER_ERROR, SESSION_INTERRUPTED, SESSION_FAILED }

data class ObservedSignal(val at: MarketTimestamp, val kind: ObservedSignalKind)

/** firstUnrecordedAt: from this time on, some input or signal did not fit the bounded log. */
data class SessionQualityInput(
    val sessionId: IngestSessionId,
    val source: MarketSourceIdentity,
    val assetClass: DatasetAssetClass,
    val symbols: List<String>,
    val startedAt: MarketTimestamp,
    val activatedAt: MarketTimestamp?,
    val endedAt: MarketTimestamp?,
    val frames: List<ObservedFrame>,
    val signals: List<ObservedSignal>,
    val firstUnrecordedAt: MarketTimestamp? = null,
)
