package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.collector.CollectorEvent.*
import com.vela.android.lab.core.marketdataset.collector.CollectorState.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CollectorStateMachineTest {
    private val permitted = mapOf(
        (IDLE to START) to STARTING,
        (STARTING to ACTIVATE) to COLLECTING, (STARTING to REQUEST_STOP) to STOPPING, (STARTING to FAIL) to FAILED,
        (COLLECTING to CONNECTION_LOST) to DEGRADED, (COLLECTING to DATA_PROBLEM) to DEGRADED,
        (COLLECTING to REQUEST_STOP) to STOPPING, (COLLECTING to FAIL) to FAILED,
        (DEGRADED to CONNECTION_LOST) to DEGRADED, (DEGRADED to DATA_PROBLEM) to DEGRADED, (DEGRADED to RECOVER) to COLLECTING,
        (DEGRADED to REQUEST_STOP) to STOPPING, (DEGRADED to FAIL) to FAILED,
        (STOPPING to CONNECTION_LOST) to STOPPING, (STOPPING to DATA_PROBLEM) to STOPPING,
        (STOPPING to COMPLETE_STOP) to STOPPED, (STOPPING to FAIL) to FAILED,
    )

    @Test fun `every state and event pair matches the documented table`() {
        for (state in CollectorState.values()) for (event in CollectorEvent.values()) {
            assertEquals(permitted[state to event], CollectorStateMachine.next(state, event), "$state + $event")
        }
        assertEquals(17, permitted.size)
    }

    @Test fun `only stopped and failed are terminal and nothing leaves them`() {
        assertEquals(listOf(STOPPED, FAILED), CollectorState.values().filter { it.terminal })
        for (state in listOf(STOPPED, FAILED)) {
            assertTrue(CollectorEvent.values().all { CollectorStateMachine.next(state, it) == null })
        }
    }
}
