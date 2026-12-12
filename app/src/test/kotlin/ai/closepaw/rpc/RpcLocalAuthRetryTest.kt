package ai.closepaw.rpc

import java.security.KeyStoreException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RpcLocalAuthRetryTest {
    @Test fun localAuthBlockRetriesAfterTwoMinutesWithUsableCredentials() {
        val lifecycle = RpcLifecycle(RpcState.CONNECTING)
        val retry = RpcLocalAuthRetry()
        lifecycle.move(retry.onBuildFailure(hasBuiltClientAuth = true, nowMs = 500L))
        assertEquals(RpcState.AUTH_BLOCKED, lifecycle.state)

        assertFalse(retry.isDue(lifecycle.state, RpcCredentialState.ENROLLED, 120_499L))
        assertFalse(retry.isDue(lifecycle.state, RpcCredentialState.EXPIRED, 120_500L))
        assertFalse(retry.isDue(lifecycle.state, RpcCredentialState.UNAVAILABLE, 120_500L))
        assertFalse(retry.isDue(lifecycle.state, RpcCredentialState.NOT_ENROLLED, 120_500L))
        assertTrue(retry.isDue(lifecycle.state, RpcCredentialState.EXPIRING_SOON, 120_500L))
        if (retry.isDue(lifecycle.state, RpcCredentialState.ENROLLED, 120_500L)) {
            lifecycle.move(RpcLifecycleEvent.EXPLICIT_RETRY)
        }

        assertEquals(RpcState.CONNECTING, lifecycle.state)
        assertFalse(retry.isDue(lifecycle.state, RpcCredentialState.ENROLLED, 120_501L))
    }

    @Test fun serverRejectionArmsAFreshLocalRetryDeadline() {
        val lifecycle = RpcLifecycle(RpcState.CONNECTING)
        val retry = RpcLocalAuthRetry()
        lifecycle.move(retry.onBuildFailure(hasBuiltClientAuth = true, nowMs = 500L))

        lifecycle.move(RpcLifecycleEvent.EXPLICIT_RETRY)
        retry.clear()
        // A transport-level auth rejection parks the manager; the manager
        // arms a fresh deadline on entry into the park (onParked), it does
        // not reuse the earlier build-failure deadline.
        lifecycle.move(rpcAuthFailureEvent(userUnlocked = true, credentialState = RpcCredentialState.ENROLLED))
        retry.onParked(nowMs = 10_000L)

        assertEquals(RpcState.AUTH_BLOCKED, lifecycle.state)
        assertFalse(retry.isDue(lifecycle.state, RpcCredentialState.ENROLLED, 129_999L))
        assertFalse(retry.isDue(lifecycle.state, RpcCredentialState.EXPIRED, 130_000L))
        assertTrue(retry.isDue(lifecycle.state, RpcCredentialState.ENROLLED, 130_000L))
        if (retry.isDue(lifecycle.state, RpcCredentialState.ENROLLED, 130_000L)) {
            lifecycle.move(RpcLifecycleEvent.EXPLICIT_RETRY)
        }
        assertEquals(RpcState.CONNECTING, lifecycle.state)
    }

    @Test fun localFailuresBackOffUntilClientAuthHasBeenBuilt() {
        val lifecycle = RpcLifecycle(RpcState.CONNECTING)
        val retry = RpcLocalAuthRetry()

        lifecycle.move(retry.onBuildFailure(hasBuiltClientAuth = false, nowMs = 500L))
        assertEquals(RpcState.BACKOFF, lifecycle.state)
        lifecycle.move(RpcLifecycleEvent.RETRY_TIMER)
        assertEquals(RpcState.CONNECTING, lifecycle.state)

        lifecycle.move(retry.onBuildFailure(hasBuiltClientAuth = true, nowMs = 1_500L))
        assertEquals(RpcState.AUTH_BLOCKED, lifecycle.state)
    }

    @Test fun localDisconnectReasonIncludesExceptionClassAndSafeMessage() {
        assertEquals(
            "client_auth_unavailable:KeyStoreException:Keystore operation failed",
            rpcClientAuthFailureReason(KeyStoreException("Keystore operation failed")),
        )
        assertEquals(
            "client_auth_unavailable:KeyStoreException:no_message",
            rpcClientAuthFailureReason(KeyStoreException()),
        )
        assertEquals(
            "client_auth_unavailable:KeyStoreException:message_redacted",
            rpcClientAuthFailureReason(KeyStoreException("synthetic private detail")),
        )
    }
}
