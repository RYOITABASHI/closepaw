package ai.closepaw.rpc

import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun RpcAdbState.json() = buildJsonObject {
    put("state", status.name)
    put("paired", paired)
    put("connection_generation", generation)
    put("last_success_at", lastSuccessAt?.toString())
    put("error_code", errorCode)
    trustProbeClassification?.let { put("trust_probe_classification", it) }
}

internal fun RpcDeviceSnapshot.wirelessState() = buildJsonObject {
    put("enabled", wirelessEnabled)
    put("listener_observed", listenerObserved)
    put("wifi_available", wifiAvailable)
    put("local_adb_state", adb.status.name)
}

internal fun RpcDeviceSnapshot.deviceState(channel: RpcChannelState, stopAll: Boolean?) = buildJsonObject {
    put("boot_id", bootId)
    put("uptime_ms", uptimeMs)
    put("lock_state", lock.name)
    put("network", network.name)
    put("tailscale_reachability", "UNKNOWN")
    put("charging", charging)
    put("battery_percent", batteryPercent)
    put("power_save", powerSave)
    put("closepaw_process", "RUNNING")
    put("executor_state", executorState)
    put("resident", resident)
    put("stop_all_active", stopAll)
    put("wireless_debugging", wirelessState())
    put("local_adb", adb.json())
    put("capabilities", capabilities(this@deviceState, channel, stopAll))
    put("last_heartbeat_at", channel.lastHeartbeatAt?.toString())
    put("safety_known", safetyKnown)
}

internal fun RpcChannelState.json() = buildJsonObject {
    put("connection_epoch", epoch)
    put("reconnect_count", reconnectCount)
    put("last_disconnect_code", lastDisconnectCode)
    put("heartbeat_rtt_ms", heartbeatRttMs)
    put("queue_depth", queueDepth)
    put("credential_expires_at", credentialExpiresAt?.toString())
    put("last_heartbeat_at", lastHeartbeatAt?.toString())
    put("credentials_valid", credentialsValid)
}

internal fun RpcChannelState.health(): RpcServiceObservation = when {
    epoch == null -> RpcServiceObservation(RpcHealth.UNHEALTHY, "DISCONNECTED", errorCode = lastDisconnectCode)
    credentialsValid == false -> RpcServiceObservation(RpcHealth.UNHEALTHY, "CREDENTIALS_INVALID")
    credentialsValid == null -> RpcServiceObservation(RpcHealth.UNKNOWN, "CREDENTIALS_UNVERIFIED")
    lastHeartbeatAt == null -> RpcServiceObservation(RpcHealth.DEGRADED, "HEARTBEAT_UNOBSERVED")
    else -> RpcServiceObservation(RpcHealth.HEALTHY, "HEARTBEAT_OBSERVED", lastHeartbeatAt, lastHeartbeatAt)
}

internal fun serviceHealth(service: RpcService, observation: RpcServiceObservation?, now: Instant) = buildJsonObject {
    put("service", service.name)
    put("health", (observation?.health ?: RpcHealth.UNKNOWN).name)
    put("evidence", observation?.evidence ?: "UNOBSERVED")
    put("last_success_at", observation?.lastSuccessAt?.toString())
    put("error_code", observation?.errorCode)
    put("restart_count", observation?.restartCount)
    observation?.failureWindowStartAt?.let { put("failure_window_start_at", it.toString()) }
    observation?.lastFailureAt?.let { put("last_failure_at", it.toString()) }
    put("checked_at", observation?.checkedAt?.toString())
    put("diagnostic_age_ms", observation?.checkedAt?.let { Duration.between(it, now).toMillis().coerceAtLeast(0) })
    put("dependencies", buildJsonObject {
        observation?.dependencies.orEmpty().forEach { (name, health) -> put(name, health.name) }
    })
}

internal fun capabilities(snapshot: RpcDeviceSnapshot, channel: RpcChannelState, stopAll: Boolean?) = buildJsonObject {
    put("version", 1)
    put("app_version", snapshot.appVersion)
    put("methods", buildJsonObject {
        RpcMethods.all.forEach { (name, method) ->
            put(name, buildJsonObject {
                put("class", method.safetyClass.name)
                put("idempotent", method.idempotent)
                put("retry_policy", method.retryPolicy.name)
                put("max_runtime_ms", method.maxRuntimeMs)
                put("required_capability", method.requiredCapability?.name)
                put("ui_effect", method.uiEffect.name)
                put("allowed_during_stop_all", method.allowedDuringStopAll)
                put("cancellable", method.cancellable)
                put("verification", method.verification.name)
                put("requires_write_lease", method.requiresWriteLease)
                val capable = when (method.requiredCapability) {
                    RpcCapability.WRITE_SECURE_SETTINGS -> snapshot.canWriteSettings == true
                    RpcCapability.LOCAL_ADB_PAIRING -> snapshot.adb.paired == true
                    null -> true
                }
                // Per-request lease and parameters are checked by the write gate.
                put("available", capable && (!method.requiresWriteLease ||
                    (channel.epoch != null && channel.credentialsValid == true &&
                        stopAll == false && snapshot.safetyKnown == true)))
            })
        }
    })
}
