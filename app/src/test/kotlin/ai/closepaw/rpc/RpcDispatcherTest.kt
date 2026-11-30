package ai.closepaw.rpc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

/**
 * Retargeted at integration: squad C's original tests drove its own
 * RpcDispatcher; they now drive squad B's canonical dispatcher with
 * squad C's method bodies in RpcMethodExecutor. Two semantic changes of
 * the canonical stack are asserted as such:
 *  - cancelling an in-flight execution records RESULT_UNKNOWN in the
 *    ledger once started (design 6.6.6), not a CANCELLED final; the
 *    cancel_request result still reports outcome CANCELLED;
 *  - max-runtime enforcement is by squad B's monotonic checkpoints, so
 *    the admission-time surface asserted here is the over-cap
 *    INVALID_ARGUMENT instead of squad C's wall-clock timeout.
 */
class RpcDispatcherTest {
    @Test fun readsExposeSeparateObservations() = runTest {
        val stack = RpcTestStack(Device())
        suspend fun result(method: String, params: kotlinx.serialization.json.JsonObject =
            kotlinx.serialization.json.JsonObject(emptyMap())) =
            stack.call(stack.request(method, params)).resultObj()

        assertEquals(JsonPrimitive("UNKNOWN"), result("get_device_state")["tailscale_reachability"])
        for (service in RpcService.entries) {
            val response = result("get_service_health", buildJsonObject {
                put("service", service.name)
            })
            assertEquals(JsonPrimitive(service.name), response["service"])
            assertTrue(response.containsKey("evidence"))
        }
        val wireless = result("get_wireless_debugging_state")
        assertEquals(JsonPrimitive(false), wireless["enabled"])
        assertEquals(JsonPrimitive(true), wireless["wifi_available"])
        assertTrue(wireless.containsKey("listener_observed"))
        val adb = result("get_local_adb_state")
        assertEquals(JsonPrimitive("AUTHENTICATED"), adb["state"])
        assertEquals(JsonPrimitive(3), adb["connection_generation"])
        assertEquals(JsonPrimitive(12), result("get_rpc_health")["heartbeat_rtt_ms"])
        val methods = result("get_capabilities")["methods"]!!.jsonObject
        assertEquals(RpcMethods.all.keys, methods.keys)
        RpcMethods.all.forEach { (name, method) ->
            val attributes = methods[name]!!.jsonObject
            assertEquals(JsonPrimitive(method.safetyClass.name), attributes["class"])
            assertEquals(JsonPrimitive(method.maxRuntimeMs), attributes["max_runtime_ms"])
        }
    }

    @Test fun runningAndLedgerAndUnknownRequests() = runTest {
        val entered = CompletableDeferred<Unit>()
        val stack = RpcTestStack(object : Device() {
            override suspend fun snapshot(): RpcDeviceSnapshot {
                entered.complete(Unit)
                awaitCancellation()
            }
        })
        val target = stack.request("get_device_state")
        val running = async { stack.call(target) }
        // The production pump tracks every offered request's job so
        // cancel_request can stop it; the test does the same.
        stack.executor.track(target.requestId, target.method, running.job)
        entered.await()

        suspend fun query(method: String, id: String): kotlinx.serialization.json.JsonObject =
            stack.call(stack.request(method, buildJsonObject { put("request_id", id) })).resultObj()

        assertEquals(JsonPrimitive("RUNNING"), query("get_request_status", target.requestId)["status"])
        val finished = stack.request("get_rpc_health")
        stack.call(finished)
        assertEquals(JsonPrimitive("SUCCEEDED"), query("get_request_status", finished.requestId)["status"])
        val unknown = java.util.UUID.randomUUID().toString()
        assertEquals(JsonPrimitive("UNKNOWN"), query("get_request_status", unknown)["status"])
        assertEquals(JsonPrimitive("COMPLETED"), query("cancel_request", finished.requestId)["outcome"])
        assertEquals(JsonPrimitive("UNKNOWN"), query("cancel_request", unknown)["outcome"])
        assertEquals(JsonPrimitive("CANCELLED"), query("cancel_request", target.requestId)["outcome"])
        running.join()
        assertTrue(running.isCancelled)
        // Canonical-stack semantics: a started execution cancelled
        // mid-flight is recorded RESULT_UNKNOWN (design 6.6.6).
        assertEquals(JsonPrimitive("RESULT_UNKNOWN"), query("get_request_status", target.requestId)["status"])
    }

    @Test fun cancelsQueuedWriteButReportsRunningWriteAsNotCancellable() = runTest {
        val reconnecting = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val device = object : Device() {
            override suspend fun reconnectAdb(beforeDisconnect: suspend () -> Unit): Boolean {
                beforeDisconnect()
                reconnecting.complete(Unit)
                finish.await()
                return true
            }
        }
        val stack = RpcTestStack(device)
        stack.grantLease()
        val first = stack.request("restart_local_adb")
        val second = stack.request("set_wireless_debugging", enabledParams(true))
        val running = async { stack.call(first) }
        stack.executor.track(first.requestId, first.method, running.job)
        reconnecting.await()
        // The second write waits on squad B's serialized write lane; it
        // has no ledger record yet, but its tracked job is cancellable.
        val queued = async(start = CoroutineStart.UNDISPATCHED) { stack.call(second) }
        stack.executor.track(second.requestId, second.method, queued.job)

        suspend fun cancelOutcome(target: RpcRequest): String? =
            (stack.call(stack.request("cancel_request", buildJsonObject {
                put("request_id", target.requestId)
            })).resultObj()["outcome"] as? JsonPrimitive)?.content

        assertEquals("NOT_CANCELLABLE", cancelOutcome(first))
        assertEquals("CANCELLED", cancelOutcome(second))
        queued.join()
        assertTrue(queued.isCancelled)
        assertFalse(device.enabled)
        finish.complete(Unit)
        assertEquals("SUCCEEDED", running.await().status())
    }

    @Test fun listenerVerificationIsOptInAndSeparateFromReadBack() = runTest {
        val device = Device()
        val stack = RpcTestStack(device)
        stack.grantLease()
        suspend fun set(enabled: Boolean, verify: Boolean) =
            stack.call(stack.request("set_wireless_debugging", buildJsonObject {
                put("enabled", enabled)
                put("verify_listener", verify)
            }))

        val plain = set(true, false)
        assertEquals("READ_BACK", (plain.effectObj()["verification"] as? JsonPrimitive)?.content)
        assertEquals(0, device.observations)
        val verified = set(true, true)
        assertEquals(false, verified.effectObj().boolean("changed"))
        assertEquals("OBSERVED", (verified.effectObj()["verification"] as? JsonPrimitive)?.content)
        assertEquals(JsonPrimitive(true), verified.resultObj()["listener_observed"])
        device.listener = false
        val missing = set(true, true)
        assertEquals("READ_BACK", (missing.effectObj()["verification"] as? JsonPrimitive)?.content)
        assertEquals(JsonPrimitive(false), missing.resultObj()["listener_observed"])
        val disabled = set(false, true)
        assertEquals(true, disabled.effectObj().boolean("changed"))
        assertEquals("READ_BACK", (disabled.effectObj()["verification"] as? JsonPrimitive)?.content)
        assertEquals(JsonPrimitive(false), disabled.resultObj()["listener_observed"])
    }

    @Test fun runtimeAndSafetyClassAreEnforced() = runTest {
        val stack = RpcTestStack(Device())
        // A read method carrying a write safety class is refused by the
        // gate's descriptor check before admission.
        val wrongClass = stack.request("get_device_state", safetyClass = SafetyClass.WRITE_RECOVERY)
        assertEquals("POLICY_DENIED", stack.call(wrongClass).errorCode())
        // A runtime above the method cap is refused at admission.
        val overCap = stack.request("get_device_state", maxRuntimeMs = 60_000)
        assertEquals("INVALID_ARGUMENT", stack.call(overCap).errorCode())
    }

    private open class Device : RpcDevice {
        var enabled = false
        var listener = true
        var observations = 0
        override suspend fun snapshot() = RpcDeviceSnapshot(
            wirelessEnabled = enabled, wifiAvailable = true, safetyKnown = true,
            canWriteSettings = true, adb = RpcAdbState(RpcAdbStatus.AUTHENTICATED, true, 3),
        )
        override suspend fun setWirelessDebugging(enabled: Boolean) { this.enabled = enabled }
        override suspend fun reconnectAdb(beforeDisconnect: suspend () -> Unit): Boolean {
            beforeDisconnect()
            return true
        }
        override suspend fun observeWirelessListener(expected: Boolean): Boolean? {
            observations++
            return listener
        }
    }
}
