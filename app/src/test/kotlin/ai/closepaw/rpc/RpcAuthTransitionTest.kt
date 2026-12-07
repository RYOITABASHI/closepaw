package ai.closepaw.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RpcAuthTransitionTest {
    @Test fun retriesAndReblocksAreDistinctFromAuthenticatedRecovery() {
        val lifecycle = RpcLifecycle(RpcState.CONNECTING)
        var last: RpcAuthTransitionKind? = null
        fun observe(event: RpcLifecycleEvent): RpcAuthTransitionKind? {
            val before = lifecycle.state
            lifecycle.move(event)
            return rpcAuthTransitionKind(before, lifecycle.state, event, last)?.also { last = it }
        }
        assertEquals(RpcAuthTransitionKind.BLOCKED, observe(RpcLifecycleEvent.AUTH_FAILURE))
        assertNull(observe(RpcLifecycleEvent.AUTH_FAILURE))
        assertEquals(RpcAuthTransitionKind.RETRY, observe(RpcLifecycleEvent.EXPLICIT_RETRY))
        assertEquals(RpcAuthTransitionKind.BLOCKED, observe(RpcLifecycleEvent.AUTH_FAILURE))
        assertEquals(RpcAuthTransitionKind.RETRY, observe(RpcLifecycleEvent.EXPLICIT_RETRY))
        assertEquals(RpcAuthTransitionKind.RECOVERED, observe(RpcLifecycleEvent.WELCOME))
        assertNull(observe(RpcLifecycleEvent.EXPLICIT_RETRY))
        assertNull(observe(RpcLifecycleEvent.WELCOME))
    }

    @Test fun recordsReconnectAfterRestoringBlockedHistory() {
        fun reconnect(last: RpcAuthTransitionKind?) = rpcAuthTransitionKind(
            RpcState.WAIT_NETWORK, RpcState.CONNECTING, RpcLifecycleEvent.NETWORK_READY, last,
        )
        assertEquals(RpcAuthTransitionKind.RETRY, reconnect(RpcAuthTransitionKind.BLOCKED))
        assertNull(reconnect(RpcAuthTransitionKind.RECOVERED))
        assertNull(reconnect(null))
    }

    @Test fun welcomeCompletesAnIncidentRestoredAfterProcessRestart() {
        fun welcome(last: RpcAuthTransitionKind?) = rpcAuthTransitionKind(
            RpcState.CONNECTING, RpcState.ACTIVE, RpcLifecycleEvent.WELCOME, last,
        )
        assertNull(welcome(null))
        assertEquals(RpcAuthTransitionKind.RECOVERED, welcome(RpcAuthTransitionKind.BLOCKED))
        assertEquals(RpcAuthTransitionKind.RECOVERED, welcome(RpcAuthTransitionKind.RETRY))
        assertNull(welcome(RpcAuthTransitionKind.RECOVERED))
    }
}
