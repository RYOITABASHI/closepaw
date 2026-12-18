package ai.closepaw.app

import ai.closepaw.app.McpSocketMonitor.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class McpSocketMonitorTest {
    @Test fun countsOnlyLocalCloseWait() {
        assertEquals(1, McpSocketMonitor.count(sequenceOf(
            " sl local_address rem_address st",
            " 0: 0100007F:2240 0100007F:AAAA 08 0",
            " 1: 0100007F:AAAA 0100007F:2240 08 0",
            " 2: 00000000:2240 00000000:0000 0A 0",
            " 3: 0100007F:2240",
        )))
    }

    @Test fun needsSustainedPressureAndCanUseFlightCountAlone() {
        val plan = McpSocketMonitor()
        assertEquals(Action.WATCH, plan.sample(0, 8, 0))
        assertEquals(Action.OK, plan.sample(10_000, 7, 15))
        assertEquals(Action.WATCH, plan.sample(20_000, null, 16))
        assertEquals(Action.WATCH, plan.sample(30_000, null, 16))
        assertEquals(Action.RESTART, plan.sample(40_000, null, 16))
    }

    @Test fun escalatesThirdRestartInWindowAndAgesOutOldBreaches() {
        val plan = McpSocketMonitor()
        fun breach(at: Long): Action {
            plan.sample(at, 8, 1)
            plan.sample(at + 10_000, 8, 1)
            return plan.sample(at + 20_000, 8, 1)
        }
        assertEquals(Action.RESTART, breach(0))
        assertEquals(Action.RESTART, breach(30_000))
        assertEquals(Action.ESCALATE, breach(60_000))
        assertEquals(Action.RESTART, breach(700_000))
    }
}
