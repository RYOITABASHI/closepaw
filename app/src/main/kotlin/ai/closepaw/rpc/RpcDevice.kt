package ai.closepaw.rpc

import java.time.Instant

internal enum class RpcAdbStatus { DISABLED, DISCOVERING, CONNECTING, AUTHENTICATED, DEGRADED, FAILED }
internal enum class RpcService { MCP_SERVER, ACCESSIBILITY, LOCAL_ADB, SHIZUKU, VIRTUAL_DISPLAY, RPC_CHANNEL }
internal enum class RpcHealth { HEALTHY, DEGRADED, UNHEALTHY, UNKNOWN }
internal enum class RpcLock { LOCKED, UNLOCKED, UNKNOWN }
internal enum class RpcNetwork { WIFI, MOBILE, ETHERNET, VPN, OTHER, OFFLINE, UNKNOWN }

internal data class RpcAdbState(
    val status: RpcAdbStatus,
    val paired: Boolean? = null,
    val generation: Long? = null,
    val lastSuccessAt: Instant? = null,
    val errorCode: String? = null,
    val trustProbeClassification: String? = null,
)

internal data class RpcServiceObservation(
    val health: RpcHealth,
    val evidence: String,
    val checkedAt: Instant? = null,
    val lastSuccessAt: Instant? = null,
    val errorCode: String? = null,
    val restartCount: Long? = null,
    val dependencies: Map<String, RpcHealth> = emptyMap(),
    val failureWindowStartAt: Instant? = null,
    val lastFailureAt: Instant? = null,
)

internal data class RpcDeviceSnapshot(
    val wirelessEnabled: Boolean? = null,
    val wifiAvailable: Boolean? = null,
    val safetyKnown: Boolean? = null,
    val canWriteSettings: Boolean? = null,
    val adb: RpcAdbState = RpcAdbState(RpcAdbStatus.DEGRADED),
    val listenerObserved: Boolean? = null,
    val bootId: String? = null,
    val uptimeMs: Long? = null,
    val lock: RpcLock = RpcLock.UNKNOWN,
    val network: RpcNetwork = RpcNetwork.UNKNOWN,
    val charging: Boolean? = null,
    val batteryPercent: Int? = null,
    val powerSave: Boolean? = null,
    val executorState: String = "UNKNOWN",
    val resident: Boolean? = null,
    val appVersion: String? = null,
    val services: Map<RpcService, RpcServiceObservation> = emptyMap(),
)

internal interface RpcDevice {
    suspend fun snapshot(): RpcDeviceSnapshot
    suspend fun setWirelessDebugging(enabled: Boolean)
    suspend fun reconnectAdb(beforeDisconnect: suspend () -> Unit): Boolean
    suspend fun observeWirelessListener(expected: Boolean): Boolean? = null

    // Android shares the recovery worker's exclusion with direct recovery writes.
    suspend fun <T> withRecoveryWrite(block: suspend () -> T): T = block()
    suspend fun wirelessSetting(): Boolean? = snapshot().wirelessEnabled
    suspend fun localAdbState(): RpcAdbState = snapshot().adb
}
