package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class RecoveryServiceHandoffDecisionTest {
    @Test fun idleRuntimeMeansWaitForServiceStartup() {
        assertEquals(
            RecoveryServiceHandoffDecision.Action.WAIT,
            RecoveryServiceHandoffDecision.decide("task-a", false, "")
        )
    }

    @Test fun matchingRuntimeTaskConfirmsHandoff() {
        assertEquals(
            RecoveryServiceHandoffDecision.Action.CONFIRMED,
            RecoveryServiceHandoffDecision.decide("task-a", true, "task-a")
        )
    }

    @Test fun anotherRunningTaskDoesNotConfirmHandoff() {
        assertEquals(
            RecoveryServiceHandoffDecision.Action.BUSY_WITH_OTHER_TASK,
            RecoveryServiceHandoffDecision.decide("task-a", true, "task-b")
        )
    }

    @Test fun blankTaskIdCannotConfirmHandoff() {
        assertEquals(
            RecoveryServiceHandoffDecision.Action.BUSY_WITH_OTHER_TASK,
            RecoveryServiceHandoffDecision.decide("", true, "task-a")
        )
    }
}
