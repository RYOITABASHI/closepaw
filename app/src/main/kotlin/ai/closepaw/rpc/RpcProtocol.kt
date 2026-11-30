package ai.closepaw.rpc

import kotlinx.serialization.Serializable

@Serializable
data class RpcHello(
    val type: String = "hello",
    val protocol_version: Int = 1,
    val rig_id: String,
    val device_id: String,
    val client_instance_id: String,
    val boot_id: String,
    val connection_id: String,
    val last_server_seq_acked: Long,
    val last_client_seq_acked: Long,
    val capabilities_digest: String,
    val stop_all: Boolean,
    val client_wall_time: String,
    val client_monotonic_ms: Long,
)

@Serializable
data class RpcWelcome(
    val type: String = "welcome",
    val session_id: String,
    val connection_epoch: Long,
    val server_wall_time: String,
    val heartbeat_interval_sec: Int,
    val heartbeat_timeout_sec: Int,
    val resume_from_server_seq: Long,
    val accepted_client_seq_through: Long,
    val write_lease: RpcWelcomeLease,
)

@Serializable
data class RpcWelcomeLease(val state: String, val reason: String?)

data class RpcResumePosition(
    val lastServerSeqAcked: Long = 0,
    val lastClientSeqAcked: Long = 0,
    val capabilitiesDigest: String = "",
)

internal const val RPC_MAX_MESSAGE_BYTES = 1_048_576

internal val RPC_JSON = kotlinx.serialization.json.Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

internal fun decodeWelcome(text: String): RpcWelcome {
    require(text.toByteArray(Charsets.UTF_8).size <= RPC_MAX_MESSAGE_BYTES)
    return RPC_JSON.decodeFromString(RpcWelcome.serializer(), text).also {
        require(it.type == "welcome" && it.session_id.isNotBlank() && it.connection_epoch >= 0)
        require(it.heartbeat_interval_sec > 0 && it.heartbeat_timeout_sec > it.heartbeat_interval_sec)
        java.time.Instant.parse(it.server_wall_time)
    }
}

// Process-stable instance ID and a boot-time estimate when Android denies access to the kernel ID.
internal val rpcClientInstanceId = java.util.UUID.randomUUID().toString()
internal val rpcBootId by lazy {
    runCatching { java.io.File("/proc/sys/kernel/random/boot_id").readText().trim() }
        .getOrNull()?.takeIf { it.isNotEmpty() }
        ?: "android-boot-" + (System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()) / 60_000
}
