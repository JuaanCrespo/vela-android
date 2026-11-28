package com.vela.android.lab.core.marketdataset.collector

enum class CollectorState {
    IDLE, STARTING, COLLECTING, DEGRADED, STOPPING, STOPPED, FAILED;

    val terminal: Boolean get() = this == STOPPED || this == FAILED
}

enum class CollectorEvent { START, ACTIVATE, CONNECTION_LOST, DATA_PROBLEM, RECOVER, REQUEST_STOP, COMPLETE_STOP, FAIL }

/** The complete transition table. null means the transition is not permitted. STOPPED and FAILED are final. */
object CollectorStateMachine {
    fun next(state: CollectorState, event: CollectorEvent): CollectorState? = when (state) {
        CollectorState.IDLE -> when (event) {
            CollectorEvent.START -> CollectorState.STARTING
            else -> null
        }
        CollectorState.STARTING -> when (event) {
            CollectorEvent.ACTIVATE -> CollectorState.COLLECTING
            CollectorEvent.REQUEST_STOP -> CollectorState.STOPPING
            CollectorEvent.FAIL -> CollectorState.FAILED
            else -> null
        }
        CollectorState.COLLECTING -> when (event) {
            CollectorEvent.CONNECTION_LOST, CollectorEvent.DATA_PROBLEM -> CollectorState.DEGRADED
            CollectorEvent.REQUEST_STOP -> CollectorState.STOPPING
            CollectorEvent.FAIL -> CollectorState.FAILED
            else -> null
        }
        CollectorState.DEGRADED -> when (event) {
            CollectorEvent.CONNECTION_LOST, CollectorEvent.DATA_PROBLEM -> CollectorState.DEGRADED
            CollectorEvent.RECOVER -> CollectorState.COLLECTING
            CollectorEvent.REQUEST_STOP -> CollectorState.STOPPING
            CollectorEvent.FAIL -> CollectorState.FAILED
            else -> null
        }
        CollectorState.STOPPING -> when (event) {
            CollectorEvent.CONNECTION_LOST, CollectorEvent.DATA_PROBLEM -> CollectorState.STOPPING
            CollectorEvent.COMPLETE_STOP -> CollectorState.STOPPED
            CollectorEvent.FAIL -> CollectorState.FAILED
            else -> null
        }
        CollectorState.STOPPED, CollectorState.FAILED -> null
    }
}
