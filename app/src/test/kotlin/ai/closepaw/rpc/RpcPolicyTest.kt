package ai.closepaw.rpc

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class RpcPolicyTest {
    @Test fun lifecycle() {
        val machine = RpcLifecycle()
        machine.move(RpcLifecycleEvent.ENABLE)
        assertEquals(RpcState.WAIT_NETWORK, machine.state)
        machine.move(RpcLifecycleEvent.NETWORK_READY)
        assertEquals(RpcState.CONNECTING, machine.state)
        machine.move(RpcLifecycleEvent.AUTH_FAILURE)
        assertEquals(RpcState.AUTH_BLOCKED, machine.state)
        machine.move(RpcLifecycleEvent.RETRY_TIMER)
        machine.move(RpcLifecycleEvent.NETWORK_READY)
        assertEquals(RpcState.AUTH_BLOCKED, machine.state)
        machine.move(RpcLifecycleEvent.EXPLICIT_RETRY)
        assertEquals(RpcState.CONNECTING, machine.state)
        machine.move(RpcLifecycleEvent.WELCOME)
        assertEquals(RpcState.ACTIVE, machine.state)
        machine.move(RpcLifecycleEvent.NETWORK_CHANGED)
        assertEquals(RpcState.DRAINING, machine.state)
        machine.move(RpcLifecycleEvent.DRAINED)
        assertEquals(RpcState.CONNECTING, machine.state)
        machine.move(RpcLifecycleEvent.IO_FAILURE)
        assertEquals(RpcState.BACKOFF, machine.state)
        machine.move(RpcLifecycleEvent.RETRY_TIMER)
        assertEquals(RpcState.CONNECTING, machine.state)
        machine.move(RpcLifecycleEvent.NETWORK_LOST)
        assertEquals(RpcState.WAIT_NETWORK, machine.state)
        machine.move(RpcLifecycleEvent.DISABLE)
        assertEquals(RpcState.DISABLED, machine.state)
    }

    @Test fun stopAllAndResume() {
        for (state in listOf(RpcState.WAIT_NETWORK, RpcState.CONNECTING, RpcState.ACTIVE, RpcState.BACKOFF)) {
            val machine = RpcLifecycle(state)
            machine.move(RpcLifecycleEvent.STOP_ALL)
            assertEquals(RpcState.SUSPENDED, machine.state)
            machine.move(RpcLifecycleEvent.NETWORK_READY)
            assertEquals(RpcState.SUSPENDED, machine.state)
            machine.move(RpcLifecycleEvent.RESUME)
            assertEquals(RpcState.WAIT_NETWORK, machine.state)
        }
        assertFalse(RpcTiming.stable(599_999))
        assertTrue(RpcTiming.stable(600_000))
    }

    @Test fun authFailureWhileLockedRetriesInsteadOfParking() {
        // (a) A failure seen while the credential store is unreachable —
        // user still locked (BFU), or the provider reads UNAVAILABLE —
        // routes to the retryable event, never to the parking one.
        assertEquals(RpcLifecycleEvent.AUTH_FAILURE_RETRYABLE,
            rpcAuthFailureEvent(userUnlocked = false, credentialState = RpcCredentialState.ENROLLED))
        assertEquals(RpcLifecycleEvent.AUTH_FAILURE_RETRYABLE,
            rpcAuthFailureEvent(userUnlocked = false, credentialState = RpcCredentialState.UNAVAILABLE))
        assertEquals(RpcLifecycleEvent.AUTH_FAILURE_RETRYABLE,
            rpcAuthFailureEvent(userUnlocked = true, credentialState = RpcCredentialState.UNAVAILABLE))
        // The retryable event lands in BACKOFF (the retry-timer state)
        // from every state an auth failure can be raised in, including a
        // previously parked AUTH_BLOCKED whose store became unreadable.
        for (state in listOf(RpcState.WAIT_NETWORK, RpcState.CONNECTING, RpcState.ACTIVE,
            RpcState.BACKOFF, RpcState.SUSPENDED, RpcState.AUTH_BLOCKED)) {
            val machine = RpcLifecycle(state)
            machine.move(RpcLifecycleEvent.AUTH_FAILURE_RETRYABLE)
            assertEquals(state.name, RpcState.BACKOFF, machine.state)
        }
        // BACKOFF exits on the retry timer once credentials recover.
        val machine = RpcLifecycle(RpcState.CONNECTING)
        machine.move(RpcLifecycleEvent.AUTH_FAILURE_RETRYABLE)
        assertEquals(RpcState.BACKOFF, machine.state)
        machine.move(RpcLifecycleEvent.RETRY_TIMER)
        assertEquals(RpcState.CONNECTING, machine.state)
    }

    @Test fun unlockEdgeTriggersImmediateRetry() {
        // (b) The tracker fires exactly once per locked-to-unlocked edge.
        val tracker = RpcUnlockTracker()
        assertFalse(tracker.sample(false))
        assertTrue(tracker.sample(true))
        assertFalse(tracker.sample(true))
        assertFalse(tracker.sample(false))
        assertTrue(tracker.sample(true))
        // The explicit retry the unlock path drives exits both the parked
        // and the backoff state immediately, without waiting for the
        // backoff deadline.
        val parked = RpcLifecycle(RpcState.AUTH_BLOCKED)
        parked.move(RpcLifecycleEvent.EXPLICIT_RETRY)
        assertEquals(RpcState.CONNECTING, parked.state)
        val backingOff = RpcLifecycle(RpcState.BACKOFF)
        backingOff.move(RpcLifecycleEvent.EXPLICIT_RETRY)
        assertEquals(RpcState.CONNECTING, backingOff.state)
    }

    @Test fun authFailureWhileUnlockedWithUsableCredentialStillParks() {
        // (c) A rejection with usable material in hand while unlocked is
        // a genuinely invalid credential: the routing keeps AUTH_FAILURE
        // and the park keeps its existing exits (explicit retry only).
        assertEquals(RpcLifecycleEvent.AUTH_FAILURE,
            rpcAuthFailureEvent(userUnlocked = true, credentialState = RpcCredentialState.ENROLLED))
        assertEquals(RpcLifecycleEvent.AUTH_FAILURE,
            rpcAuthFailureEvent(userUnlocked = true, credentialState = RpcCredentialState.EXPIRING_SOON))
        assertEquals(RpcLifecycleEvent.AUTH_FAILURE,
            rpcAuthFailureEvent(userUnlocked = true, credentialState = RpcCredentialState.EXPIRED))
        val machine = RpcLifecycle(RpcState.CONNECTING)
        machine.move(RpcLifecycleEvent.AUTH_FAILURE)
        assertEquals(RpcState.AUTH_BLOCKED, machine.state)
        machine.move(RpcLifecycleEvent.RETRY_TIMER)
        machine.move(RpcLifecycleEvent.NETWORK_READY)
        assertEquals(RpcState.AUTH_BLOCKED, machine.state)
    }

    @Test fun stopAllUnknownTrapEscape() {
        // Design regression (i) / F3: a manager born while the unified
        // STOP-ALL state was still unknown (its birth sync pass ran
        // before McpMaintenance existed) is held by the fail-closed
        // reading: STOP_ALL suspends it and it must not dial. Once the
        // state is determined clear — which the manager now re-evaluates
        // itself on every tick — RESUME returns it to WAIT_NETWORK and
        // the ordinary dial path proceeds in the same tick, with no
        // second sync pass and no process restart.
        val machine = RpcLifecycle()
        machine.move(RpcLifecycleEvent.ENABLE)
        machine.move(RpcLifecycleEvent.NETWORK_READY)
        assertEquals(RpcState.CONNECTING, machine.state)
        machine.move(RpcLifecycleEvent.STOP_ALL)
        assertEquals(RpcState.SUSPENDED, machine.state)
        machine.move(RpcLifecycleEvent.NETWORK_READY)
        assertEquals(RpcState.SUSPENDED, machine.state)
        machine.move(RpcLifecycleEvent.RESUME)
        assertEquals(RpcState.WAIT_NETWORK, machine.state)
        machine.move(RpcLifecycleEvent.NETWORK_READY)
        assertEquals(RpcState.CONNECTING, machine.state)
        machine.move(RpcLifecycleEvent.WELCOME)
        assertEquals(RpcState.ACTIVE, machine.state)
    }

    @Test fun explicitRetryCannotCreateAManager() {
        // Design regression (ii): the unlock poke (EXPLICIT_RETRY) only
        // un-parks an existing manager. A lifecycle whose manager was
        // never created stays DISABLED under the poke — creation is the
        // residency sync's job, which is why F1 gives that sync its own
        // driver instead of relying on pokes.
        val machine = RpcLifecycle()
        machine.move(RpcLifecycleEvent.EXPLICIT_RETRY)
        assertEquals(RpcState.DISABLED, machine.state)
    }

    @Test fun runtimeCompletionPredicate() {
        // Design regression (iii) / F5: the method runtime is completed
        // retroactively exactly when a manager exists without one and
        // an enrolled identity has become readable.
        assertTrue(rpcRuntimeCompletionNeeded(
            managerPresent = true, runtimePresent = false, identityPresent = true))
        assertFalse(rpcRuntimeCompletionNeeded(
            managerPresent = true, runtimePresent = true, identityPresent = true))
        assertFalse(rpcRuntimeCompletionNeeded(
            managerPresent = true, runtimePresent = false, identityPresent = false))
        assertFalse(rpcRuntimeCompletionNeeded(
            managerPresent = false, runtimePresent = false, identityPresent = true))
    }

    @Test fun timingBounds() {
        val upper: (Long) -> Long = { it }
        assertEquals(0L, RpcTiming.backoff(0, null) { 0 })
        assertEquals(1_000L, RpcTiming.backoff(0, null, upper))
        assertEquals(4_000L, RpcTiming.backoff(2, null, upper))
        assertEquals(300_000L, RpcTiming.backoff(Int.MAX_VALUE, null, upper))
        assertEquals(600_000L, RpcTiming.backoff(0, 600_000, upper))
        assertEquals(40_500L, RpcTiming.heartbeat { 0 })
        assertEquals(49_500L, RpcTiming.heartbeat(upper))
        assertEquals(105_000L, RpcTiming.HEARTBEAT_TIMEOUT_MS)
    }

    @Test fun fencingSurvivesDisconnect() {
        val fence = RpcEpoch()
        assertTrue(fence.adopt(8))
        assertEquals(8L, fence.current)
        assertTrue(fence.accepts(8))
        assertFalse(fence.accepts(7))
        assertFalse(fence.accepts(9))
        assertTrue(fence.accepts(null))
        fence.invalidate()
        assertNull(fence.current)
        assertFalse(fence.accepts(null))
        assertFalse(fence.adopt(7))
        assertTrue(fence.adopt(9))
    }

    @Test fun wireNames() {
        val hello = RpcHello(rig_id = "rig", device_id = "device", client_instance_id = "instance",
            boot_id = "boot", connection_id = "connection", last_server_seq_acked = 3,
            last_client_seq_acked = 4, capabilities_digest = "digest", stop_all = false,
            client_wall_time = "2026-11-30T12:00:00Z", client_monotonic_ms = 10)
        val welcome = RpcWelcome(session_id = "session", connection_epoch = 10,
            server_wall_time = "2026-11-30T12:00:00Z", heartbeat_interval_sec = 45,
            heartbeat_timeout_sec = 105, resume_from_server_seq = 4,
            accepted_client_seq_through = 4, write_lease = RpcWelcomeLease("denied", "stop_all"))
        val json = Json { encodeDefaults = true }
        val helloText = json.encodeToString(hello)
        val welcomeText = json.encodeToString(welcome)
        assertEquals(hello, json.decodeFromString<RpcHello>(helloText))
        assertEquals(welcome, json.decodeFromString<RpcWelcome>(welcomeText))
        assertEquals("type protocol_version rig_id device_id client_instance_id boot_id connection_id last_server_seq_acked last_client_seq_acked capabilities_digest stop_all client_wall_time client_monotonic_ms".split(' ').toSet(),
            json.parseToJsonElement(helloText).jsonObject.keys)
        assertEquals("type session_id connection_epoch server_wall_time heartbeat_interval_sec heartbeat_timeout_sec resume_from_server_seq accepted_client_seq_through write_lease".split(' ').toSet(),
            json.parseToJsonElement(welcomeText).jsonObject.keys)
        assertEquals(setOf("state", "reason"), json.parseToJsonElement(welcomeText).jsonObject
            .getValue("write_lease").jsonObject.keys)
    }

    @Test fun credentialWindowsAndRotation() {
        val now = 1_000L
        val expiry = now + CredentialRotationPlanner.RENEWAL_WINDOW_MS
        assertEquals(RpcCredentialState.NOT_ENROLLED, classifyCredential(null, now))
        assertEquals(RpcCredentialState.EXPIRING_SOON, classifyCredential(expiry, now))
        assertEquals(RpcCredentialState.ENROLLED, classifyCredential(expiry + 1, now))
        assertEquals(RpcCredentialState.EXPIRED, classifyCredential(now, now))
        assertEquals(RpcRotationAction.ISSUE_NEXT, CredentialRotationPlanner.plan(expiry, null, false, now))
        assertEquals(RpcRotationAction.TRY_NEXT, CredentialRotationPlanner.plan(expiry, now, false, now))
        assertEquals(RpcRotationAction.RETIRE_CURRENT, CredentialRotationPlanner.plan(expiry, now, true, now))
        assertEquals(RpcRotationAction.NEXT_ONLY, CredentialRotationPlanner.plan(
            expiry, now, false, now + CredentialRotationPlanner.MAX_OVERLAP_MS))
    }
}
