package run.freefall.android

import org.junit.Assert.*
import org.junit.Test

class RustTaskTest {
    @Test fun waitsForRiskAndCompletionAndFreshObservation() {
        val task = RustTask("tap",true,true,0)
        assertTrue(task.event("begin","seq" to 1).getBoolean("check_done"))
        val step = RustBrain.json("line" to "press #1","risky" to false)
        assertEquals("check_risk",task.event("plan","seq" to 1,"step" to step).getString("effect"))
        assertEquals("wait",task.event("poll","seq" to 1).getString("effect"))
        task.event("done","seq" to 1,"value" to 0.1)
        task.event("risk","seq" to 1,"value" to null)
        val command = task.event("poll","seq" to 1)
        assertEquals("execute",command.getString("effect"))
        assertTrue(command.getBoolean("confirm"))
        assertEquals("wait",task.event("poll","seq" to 1).getString("effect"))
        assertTrue(runCatching { task.event("begin","seq" to 2) }.isFailure)
        task.event("ack","seq" to 1,"ok" to true,"after" to 3)
        assertEquals(listOf("press #1 -> OK"),task.history)
        assertTrue(runCatching { task.event("begin","seq" to 3) }.isFailure)
        assertEquals("plan",task.event("begin","seq" to 4).getString("effect"))
    }
    @Test fun invalidatedRoundCannotDispatch() {
        val task = RustTask("tap",true,true,0)
        task.event("begin","seq" to 1)
        assertEquals("check_replan",task.event("changed","seq" to 1).getString("effect"))
        assertEquals("retry",task.event("replan","seq" to 1,"value" to 0.9).getString("effect"))
        task.event("restart","seq" to 2,"reason" to "stale")
        task.event("begin","seq" to 3)
        assertTrue(runCatching { task.event("done","seq" to 1,"value" to 1.0) }.isFailure)
    }
}
