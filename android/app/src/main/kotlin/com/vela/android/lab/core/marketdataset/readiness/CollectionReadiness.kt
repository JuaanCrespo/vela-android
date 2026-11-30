package com.vela.android.lab.core.marketdataset.readiness

import com.vela.android.lab.core.marketdataset.domain.MarketTimestamp

/** The user facing states of a collection. There is no state for success that was not established. */
enum class CollectionPhase {
    NOT_STARTED, PREPARING, ACTIVE,
    /** Still collecting, while it moves to a new session. */
    ROTATING,
    /** A stop was asked and has not begun to be carried out. */
    STOP_REQUESTED,
    /** Ending, with the end not yet recorded. */
    STOPPING,
    /** The end is recorded. */
    STOPPED, REVIEW_REQUIRED,
}

/** UNKNOWN: it cannot be established whether anything needs recovery. */
enum class RecoveryReadiness { NOT_NEEDED, REQUIRED, VERIFIED, UNKNOWN }

enum class IntegrityReadiness { VERIFIED, UNVERIFIED, VIOLATION, UNKNOWN }

enum class ReadinessBlocker {
    NOT_INITIALIZED, DATABASE_MISSING, READINESS_UNAVAILABLE, OWNED_ELSEWHERE, INTEGRITY_UNVERIFIED, INTEGRITY_VIOLATION,
    TRUSTED_CLOCK_UNAVAILABLE, SESSION_RECOVERY_REQUIRED, UNKNOWN_PERSISTENCE, REVIEW_REQUIRED, SESSION_FAILED,
    /** The dataset has no room for another session. What it holds stays readable. */
    CAPACITY_EXHAUSTED,
    /** Collection on this device has not been approved. */
    RUNTIME_NOT_APPROVED,
}

/** What could be observed about the dataset a collector would write into. */
enum class DatasetReadiness {
    NOT_INITIALIZED, DATABASE_MISSING, OWNED_ELSEWHERE, UNAVAILABLE, INTEGRITY_UNVERIFIED, INTEGRITY_VIOLATION,
    VERIFIED, UNRESOLVED_OPERATION, RECOVERY_REQUIRED, REVIEW_REQUIRED,
}

enum class SessionReadiness {
    PREPARING, ACTIVE, ROTATING, STOP_REQUESTED, STOPPING, STOPPED, FAILED;

    /** Input is still being taken, so a stop can be asked. */
    val running: Boolean get() = this == PREPARING || this == ACTIVE || this == ROTATING
    /** Asked to end and not yet known to have ended. */
    val ending: Boolean get() = this == STOP_REQUESTED || this == STOPPING
}

/**
 * Observed facts, all supplied by whoever observed them. clockUsable null: no trusted time was asked. A null count or
 * time means unknown. simulated: the facts come from a test fixture, which every presentation must say.
 */
data class CollectionFacts(
    val dataset: DatasetReadiness,
    val session: SessionReadiness? = null,
    val clockUsable: Boolean? = null,
    val storedReceipts: Long? = null,
    val lastInformationAt: MarketTimestamp? = null,
    /** An interrupted collection was recovered and verified by this owner. */
    val recovered: Boolean = false,
    val runtimeApproved: Boolean = false,
    val simulated: Boolean = false,
    val capacityExhausted: Boolean = false,
)

data class CollectionReadinessSnapshot(
    val phase: CollectionPhase,
    val blockers: Set<ReadinessBlocker>,
    val lastInformationAt: MarketTimestamp?,
    val storedReceipts: Long?,
    val recovery: RecoveryReadiness,
    val integrity: IntegrityReadiness,
    val simulated: Boolean,
    /** What the collector's run is doing, whatever the phase says needs attention. null: no run was observed. */
    val session: SessionReadiness? = null,
) {
    /** A start may be offered only when nothing at all stands in the way. */
    val canStart: Boolean get() = blockers.isEmpty() && (phase == CollectionPhase.NOT_STARTED || phase == CollectionPhase.STOPPED)
    /** A run that is taking input can always be asked to stop, also while something needs review. */
    val canStop: Boolean get() = session?.running == true
}

/** Pure: the same facts always give the same snapshot. Without facts nothing is known and nothing may start. */
object CollectionReadiness {
    fun assess(facts: CollectionFacts?): CollectionReadinessSnapshot {
        if (facts == null) {
            return CollectionReadinessSnapshot(CollectionPhase.NOT_STARTED,
                setOf(ReadinessBlocker.NOT_INITIALIZED, ReadinessBlocker.RUNTIME_NOT_APPROVED), null, null,
                RecoveryReadiness.UNKNOWN, IntegrityReadiness.UNKNOWN, simulated = false)
        }
        val blockers = linkedSetOf<ReadinessBlocker>()
        when (facts.dataset) {
            DatasetReadiness.NOT_INITIALIZED -> blockers += ReadinessBlocker.NOT_INITIALIZED
            DatasetReadiness.DATABASE_MISSING -> blockers += ReadinessBlocker.DATABASE_MISSING
            DatasetReadiness.OWNED_ELSEWHERE -> blockers += ReadinessBlocker.OWNED_ELSEWHERE
            DatasetReadiness.UNAVAILABLE -> blockers += ReadinessBlocker.READINESS_UNAVAILABLE
            DatasetReadiness.INTEGRITY_UNVERIFIED -> blockers += ReadinessBlocker.INTEGRITY_UNVERIFIED
            DatasetReadiness.INTEGRITY_VIOLATION -> blockers += ReadinessBlocker.INTEGRITY_VIOLATION
            DatasetReadiness.UNRESOLVED_OPERATION -> blockers += ReadinessBlocker.UNKNOWN_PERSISTENCE
            DatasetReadiness.RECOVERY_REQUIRED -> blockers += ReadinessBlocker.SESSION_RECOVERY_REQUIRED
            DatasetReadiness.REVIEW_REQUIRED -> blockers += ReadinessBlocker.REVIEW_REQUIRED
            DatasetReadiness.VERIFIED -> Unit
        }
        if (facts.session == SessionReadiness.FAILED) blockers += ReadinessBlocker.SESSION_FAILED
        if (facts.capacityExhausted) blockers += ReadinessBlocker.CAPACITY_EXHAUSTED
        if (facts.clockUsable != true) blockers += ReadinessBlocker.TRUSTED_CLOCK_UNAVAILABLE
        if (!facts.runtimeApproved) blockers += ReadinessBlocker.RUNTIME_NOT_APPROVED
        val phase = if (blockers.any { it in NEEDS_REVIEW }) CollectionPhase.REVIEW_REQUIRED else when (facts.session) {
            SessionReadiness.ACTIVE -> CollectionPhase.ACTIVE
            SessionReadiness.PREPARING -> CollectionPhase.PREPARING
            SessionReadiness.ROTATING -> CollectionPhase.ROTATING
            SessionReadiness.STOP_REQUESTED -> CollectionPhase.STOP_REQUESTED
            SessionReadiness.STOPPING -> CollectionPhase.STOPPING
            SessionReadiness.STOPPED -> CollectionPhase.STOPPED
            SessionReadiness.FAILED, null -> CollectionPhase.NOT_STARTED
        }
        // Counts and times describe stored data only when that data is verified.
        val verified = facts.dataset == DatasetReadiness.VERIFIED || facts.dataset == DatasetReadiness.RECOVERY_REQUIRED ||
            facts.dataset == DatasetReadiness.REVIEW_REQUIRED
        val recovery = when {
            facts.dataset == DatasetReadiness.RECOVERY_REQUIRED || facts.dataset == DatasetReadiness.UNRESOLVED_OPERATION ->
                RecoveryReadiness.REQUIRED
            !verified -> RecoveryReadiness.UNKNOWN
            facts.recovered -> RecoveryReadiness.VERIFIED
            else -> RecoveryReadiness.NOT_NEEDED
        }
        val integrity = when {
            verified -> IntegrityReadiness.VERIFIED
            facts.dataset == DatasetReadiness.INTEGRITY_VIOLATION -> IntegrityReadiness.VIOLATION
            facts.dataset == DatasetReadiness.INTEGRITY_UNVERIFIED -> IntegrityReadiness.UNVERIFIED
            else -> IntegrityReadiness.UNKNOWN
        }
        return CollectionReadinessSnapshot(phase, blockers, facts.lastInformationAt.takeIf { verified },
            facts.storedReceipts.takeIf { verified }, recovery, integrity, facts.simulated, facts.session)
    }

    private val NEEDS_REVIEW = setOf(ReadinessBlocker.INTEGRITY_UNVERIFIED, ReadinessBlocker.INTEGRITY_VIOLATION,
        ReadinessBlocker.UNKNOWN_PERSISTENCE, ReadinessBlocker.SESSION_RECOVERY_REQUIRED, ReadinessBlocker.REVIEW_REQUIRED,
        ReadinessBlocker.SESSION_FAILED)
}
