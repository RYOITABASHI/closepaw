package ai.closepaw.rpc

import ai.closepaw.BuildConfig
import ai.closepaw.adb.AdbShellChannel
import ai.closepaw.adb.AdbTlsTrust
import ai.closepaw.adb.discoverAdbPort
import ai.closepaw.app.AgentService
import ai.closepaw.app.McpDeviceOps
import ai.closepaw.app.McpMaintenance
import ai.closepaw.app.McpProbeSnapshot
import ai.closepaw.app.McpServerController
import ai.closepaw.app.canWriteSecureSettings
import ai.closepaw.mcp.ADB_WIFI_ENABLED
import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/** Owned by the RPC receiver. Uses the maintenance worker's shared local ADB client. */
internal class AndroidRpcDevice(context: Context) : RpcDevice {
    private val app = context.applicationContext
    private val deviceOps = McpDeviceOps(app) {}
    private val bootId: String? by lazy {
        readSystem {
            Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT).toString()
        }
    }

    override suspend fun snapshot(): RpcDeviceSnapshot = withContext(Dispatchers.IO) {
        val worker = McpMaintenance.active
        val recovery = worker?.status()
        val channel = worker?.rpcAdbChannel
        val enabled = readWirelessSetting()
        val battery = app.getSystemService(BatteryManager::class.java)
        val executor = AgentService.instance
        val observedAt = Instant.now()
        val adb = adbState(channel, enabled, recovery)
        val lock = readSystem { app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked }
        RpcDeviceSnapshot(
            wirelessEnabled = enabled,
            wifiAvailable = wifiAvailable(),
            safetyKnown = worker?.rpcRecoverySafe(),
            canWriteSettings = app.canWriteSecureSettings(),
            adb = adb,
            listenerObserved = listenerEvidence(channel, enabled, observedAt),
            bootId = bootId,
            uptimeMs = SystemClock.elapsedRealtime(),
            lock = when (lock) {
                true -> RpcLock.LOCKED
                false -> RpcLock.UNLOCKED
                null -> RpcLock.UNKNOWN
            },
            network = networkType(),
            charging = readSystem { battery?.isCharging },
            batteryPercent = readSystem {
                battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
            },
            powerSave = readSystem { app.getSystemService(PowerManager::class.java)?.isPowerSaveMode },
            executorState = when {
                executor == null -> "UNAVAILABLE"
                executor.isSessionBusy() -> "BUSY"
                else -> "IDLE"
            },
            resident = recovery.bool("resident"),
            appVersion = BuildConfig.VERSION_NAME,
            services = services(worker, recovery, adb, executor != null, observedAt),
        )
    }

    override suspend fun <T> withRecoveryWrite(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        val worker = McpMaintenance.active
        if (worker == null) block() else worker.withRpcRecoveryWrite { block() }
    }

    override suspend fun setWirelessDebugging(enabled: Boolean) = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (enabled) deviceOps.enableWirelessDebugging() else deviceOps.disableWirelessDebugging()
    }

    override suspend fun wirelessSetting(): Boolean? = withContext(Dispatchers.IO) { readWirelessSetting() }

    override suspend fun localAdbState(): RpcAdbState = withContext(Dispatchers.IO) {
        val worker = McpMaintenance.active
        adbState(worker?.rpcAdbChannel, readWirelessSetting(), worker?.status())
    }

    override suspend fun reconnectAdb(beforeDisconnect: suspend () -> Unit): Boolean =
        McpMaintenance.active?.rpcAdbChannel?.reconnectClient(beforeDisconnect) ?: false

    override suspend fun observeWirelessListener(expected: Boolean): Boolean? = withContext(Dispatchers.IO) {
        // DNS-SD observation never promotes a port or initiates a connection.
        try {
            discoverAdbPort(app, timeoutMs = 1_500) != null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun readWirelessSetting(): Boolean? = readSystem {
        when (Settings.Global.getString(app.contentResolver, ADB_WIFI_ENABLED)) {
            "1" -> true
            "0" -> false
            else -> null
        }
    }

    private fun wifiAvailable(): Boolean? = readSystem {
        app.getSystemService(ConnectivityManager::class.java)?.let { manager ->
            @Suppress("DEPRECATION")
            val networks = manager.allNetworks
            val capabilities = networks.map { manager.getNetworkCapabilities(it) }
            when {
                capabilities.any { it?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true } -> true
                capabilities.any { it == null } -> null
                else -> false
            }
        }
    }

    private fun networkType(): RpcNetwork = readSystem {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return@readSystem RpcNetwork.UNKNOWN
        val active = manager.activeNetwork ?: return@readSystem RpcNetwork.OFFLINE
        val caps = manager.getNetworkCapabilities(active) ?: return@readSystem RpcNetwork.UNKNOWN
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> RpcNetwork.VPN
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> RpcNetwork.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> RpcNetwork.MOBILE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> RpcNetwork.ETHERNET
            else -> RpcNetwork.OTHER
        }
    } ?: RpcNetwork.UNKNOWN

    private fun adbState(channel: AdbShellChannel?, enabled: Boolean?, recovery: JsonObject?): RpcAdbState {
        val paired = channel?.paired
        val activity = channel?.connectionActivity
        val error = channel?.lastConnectionError ?: recovery.code("adb").takeIf { it == "CHECK_FAILED" }
        val status = when {
            channel?.isConnected() == true -> RpcAdbStatus.AUTHENTICATED
            activity == AdbShellChannel.ConnectionActivity.DISCOVERING -> RpcAdbStatus.DISCOVERING
            activity == AdbShellChannel.ConnectionActivity.CONNECTING -> RpcAdbStatus.CONNECTING
            enabled == false -> RpcAdbStatus.DISABLED
            error != null -> RpcAdbStatus.FAILED
            else -> RpcAdbStatus.DEGRADED
        }
        return RpcAdbState(
            status, paired, channel?.connectionGeneration,
            channel?.portStatus()?.lastSuccessfulAt?.let(Instant::ofEpochMilli), error,
            trustProbeClassification = channel?.confirmedTrustLoss()?.let { AdbTlsTrust.CERT_REJECTED.name },
        )
    }

    private fun listenerEvidence(channel: AdbShellChannel?, enabled: Boolean?, now: Instant): Boolean? {
        val ageMs = channel?.portStatus()?.discoveredAt?.let { now.toEpochMilli() - it }
        return true.takeIf { enabled == true && ageMs != null && ageMs in 0L..5_000L }
    }

    private fun services(
        worker: McpMaintenance?, recovery: JsonObject?, adb: RpcAdbState, bound: Boolean, now: Instant,
    ): Map<RpcService, RpcServiceObservation> {
        val checked = (recovery?.get("lastCheckAtMs") as? JsonPrimitive)?.longOrNull?.let(Instant::ofEpochMilli)
        val accessibility = recovery.code("accessibility")
        val adbCheck = recovery.code("adb")
        val shizuku = recovery.code("shizuku")
        val adbHealthy = adb.status == RpcAdbStatus.AUTHENTICATED || recovery.bool("adbConnected") == true
        val adbHealth = when {
            adbHealthy -> RpcHealth.HEALTHY
            adb.status == RpcAdbStatus.FAILED -> RpcHealth.UNHEALTHY
            worker == null -> RpcHealth.UNKNOWN
            else -> RpcHealth.DEGRADED
        }
        val shizukuHealth = when {
            recovery.bool("shizukuAlive") == false -> RpcHealth.UNHEALTHY
            recovery.bool("shizukuAlive") == true && recovery.bool("shizukuPermissionGranted") == true -> RpcHealth.HEALTHY
            shizuku == "PERMISSION_MISSING" -> RpcHealth.DEGRADED
            else -> RpcHealth.UNKNOWN
        }
        val vdActive = worker?.rpcVirtualDisplayActive() == true
        val mcp = mcpServiceHealth(
            McpServerController.state.value, McpServerController.probeSnapshot, SystemClock.elapsedRealtime(),
        )
        return mapOf(
            RpcService.MCP_SERVER to mcp,
            RpcService.ACCESSIBILITY to RpcServiceObservation(
                when {
                    !bound -> RpcHealth.UNHEALTHY
                    accessibility == "READY" -> RpcHealth.HEALTHY
                    else -> RpcHealth.DEGRADED
                },
                if (bound) accessibility ?: "BOUND" else "UNBOUND", checked ?: now,
                checked.takeIf { accessibility == "READY" }, "CHECK_FAILED".takeIf { accessibility == it },
            ),
            RpcService.LOCAL_ADB to RpcServiceObservation(
                adbHealth, if (adbHealthy) "CONNECTED" else adbCheck ?: adb.status.name,
                now, adb.lastSuccessAt, adb.errorCode,
            ),
            RpcService.SHIZUKU to RpcServiceObservation(
                shizukuHealth, shizuku ?: "UNOBSERVED", checked,
                checked.takeIf { shizuku == "READY" }, "CHECK_FAILED".takeIf { shizuku == it },
            ),
            RpcService.VIRTUAL_DISPLAY to RpcServiceObservation(
                if (vdActive) RpcHealth.HEALTHY else RpcHealth.UNKNOWN,
                if (vdActive) "SESSION_ACTIVE" else "NO_ACTIVE_SESSION",
                now, now.takeIf { vdActive },
                dependencies = mapOf("SHIZUKU" to shizukuHealth, "LOCAL_ADB" to adbHealth),
            ),
        )
    }

    private fun JsonObject?.bool(key: String) = (this?.get(key) as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject?.code(key: String): String? = when (val value = (this?.get(key) as? JsonPrimitive)?.content) {
        "ready", "unavailable", "connected", "unpaired", "permission_missing",
        "wireless_debugging_enabling", "pending" -> value.uppercase(java.util.Locale.ROOT)
        else -> "CHECK_FAILED".takeIf { value?.startsWith("error:") == true }
    }

    private inline fun <T> readSystem(block: () -> T?): T? = try {
        block()
    } catch (_: SecurityException) {
        null
    } catch (_: Settings.SettingNotFoundException) {
        null
    }
}

/** Only probe machinery supplies timestamps. Reading health can age evidence but cannot renew it. */
internal fun mcpServiceHealth(
    state: McpServerController.State,
    probe: McpProbeSnapshot,
    elapsedMs: Long,
): RpcServiceObservation {
    val outcome = probe.lastOutcomeAtMs
    val (health, evidence) = when (state) {
        McpServerController.State.Off -> RpcHealth.UNHEALTHY to "SERVER_OFF"
        is McpServerController.State.Failed -> RpcHealth.UNHEALTHY to "SERVER_FAILED"
        is McpServerController.State.Running -> when {
            probe.recovering -> RpcHealth.UNHEALTHY to "LISTENER_RECOVERING"
            outcome == null -> RpcHealth.UNKNOWN to "PROBE_PENDING"
            elapsedMs - outcome > 90_000L -> RpcHealth.DEGRADED to "PROBE_STALE"
            // Even a long streak can be worker pressure. Only the monitor confirms a failure.
            probe.consecutiveProbeFailures > 0 -> RpcHealth.DEGRADED to "PROBE_FAILING"
            probe.lastProbeSuccessAtMs == outcome -> RpcHealth.HEALTHY to "PROBE_OK"
            else -> RpcHealth.UNKNOWN to "PROBE_PENDING"
        }
    }
    val checked = when {
        state !is McpServerController.State.Running -> null
        probe.recovering -> probe.lastRestartAt
        else -> probe.lastOutcomeWallMs
    }
    return RpcServiceObservation(
        health, evidence,
        checkedAt = checked?.let(Instant::ofEpochMilli),
        lastSuccessAt = probe.lastProbeSuccessWallMs?.let(Instant::ofEpochMilli),
        errorCode = "SERVER_FAILED".takeIf { state is McpServerController.State.Failed },
        restartCount = probe.restartCount.toLong(),
        failureWindowStartAt = probe.failureWindowStartWallMs?.let(Instant::ofEpochMilli),
        lastFailureAt = probe.lastFailureWallMs?.let(Instant::ofEpochMilli),
    )
}
