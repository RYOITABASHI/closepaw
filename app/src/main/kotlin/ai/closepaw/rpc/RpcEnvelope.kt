package ai.closepaw.rpc

import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

enum class MessageType(val wireName: String, val maxBytes: Int) {
    REQUEST("request", 64 * 1024), RESPONSE("response", 256 * 1024), EVENT("event", 64 * 1024),
}

@Serializable
enum class RetryPolicy { RETRY_IF_NOT_STARTED, NEVER_RETRY, SAFE_RETRY }
@Serializable
enum class SafetyClass { READ_ONLY, WRITE_RECOVERY, DEVICE_CONTROL, OWNER_INTERACTIVE }
enum class UiEffect { NONE, UI, IME, UNKNOWN }
enum class ResponsePhase { ACCEPTED, FINAL }
enum class ResponseStatus { ACCEPTED, RUNNING, SUCCEEDED, FAILED, REJECTED, EXPIRED, RESULT_UNKNOWN }
enum class RpcErrorCode {
    INVALID_ARGUMENT, UNKNOWN_METHOD, UNSUPPORTED_VERSION, UNAUTHORIZED, POLICY_DENIED,
    STOP_ALL_ACTIVE, SAFETY_STATE_UNKNOWN, DEADLINE_EXCEEDED, MAX_RUNTIME_EXCEEDED,
    PRECONDITION_FAILED, DUPLICATE_REQUEST, NONCE_REPLAY, CONNECTION_FENCED, BUSY,
    INTERNAL_ERROR, RESULT_UNKNOWN,
}

data class RpcEnvelope(
    val protocolVersion: Int,
    val schemaVersion: Int,
    val messageId: String,
    val type: MessageType,
    val sessionId: String,
    val connectionEpoch: Long,
    val seq: Long,
    val sentAt: Instant,
    val body: JsonObject,
    val extensions: JsonObject = JsonObject(emptyMap()),
) {
    override fun toString(): String = "RpcEnvelope(messageId=$messageId, type=$type, seq=$seq)"

    fun request(): RpcRequest {
        require(type == MessageType.REQUEST)
        return RpcRequest.fromJson(body)
    }

    fun response(): RpcResponse {
        require(type == MessageType.RESPONSE)
        return RpcResponse.fromJson(body)
    }

    fun event(): RpcEvent {
        require(type == MessageType.EVENT)
        return RpcEvent.fromJson(body)
    }
}

data class RpcSafety(
    val safetyClass: SafetyClass,
    val requiresWriteLease: Boolean,
    val requiresKnownSafeState: Boolean,
    val uiEffect: UiEffect,
)

data class RpcRequest(
    val requestId: String,
    val method: String,
    val params: JsonObject,
    val createdAt: Instant,
    val expiresAt: Instant,
    val maxRuntimeMs: Long,
    val retryPolicy: RetryPolicy,
    val idempotencyKey: String?,
    val nonce: String,
    val safety: RpcSafety,
    val trace: JsonObject,
    val relativeTtlMs: Long? = null,
) {
    override fun toString(): String = "RpcRequest(requestId=$requestId)"

    fun toJson(): JsonObject = buildJsonObject {
        put("request_id", requestId)
        put("method", method)
        put("params", params)
        put("created_at", createdAt.toString())
        put("expires_at", expiresAt.toString())
        put("max_runtime_ms", maxRuntimeMs)
        put("retry_policy", retryPolicy.name)
        idempotencyKey?.let { put("idempotency_key", it) }
        put("nonce", nonce)
        putJsonObject("safety") {
            put("class", safety.safetyClass.name)
            put("requires_write_lease", safety.requiresWriteLease)
            put("requires_known_safe_state", safety.requiresKnownSafeState)
            put("ui_effect", safety.uiEffect.name)
        }
        put("trace", trace)
        relativeTtlMs?.let { put("relative_ttl_ms", it) }
    }

    companion object {
        fun fromJson(body: JsonObject): RpcRequest = with(body) {
            val safety = obj("safety")
            val safetyClass = enumValueOf<SafetyClass>(safety.string("class"))
            val key = optionalString("idempotency_key")
            val trace = obj("trace").validateTrace("incident_id", "reconcile_request_id")
            require(safetyClass == SafetyClass.READ_ONLY || key != null)
            RpcRequest(
                uuid("request_id"), string("method"), obj("params"), instant("created_at"),
                instant("expires_at"), number("max_runtime_ms").also { require(it > 0) },
                enumValueOf(string("retry_policy")), key, string("nonce"),
                RpcSafety(safetyClass, safety.bool("requires_write_lease"),
                    safety.bool("requires_known_safe_state"), enumValueOf(safety.string("ui_effect"))),
                trace, this["relative_ttl_ms"]?.let { number("relative_ttl_ms").also { require(it > 0) } },
            )
        }
    }
}

data class RpcError(val code: RpcErrorCode, val message: String, val retryable: Boolean)

data class RpcResponse(
    val requestId: String,
    val phase: ResponsePhase,
    val status: ResponseStatus,
    val acceptedAt: Instant?,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    val result: JsonElement?,
    val effect: JsonObject?,
    val error: RpcError?,
) {
    companion object {
        fun fromJson(body: JsonObject): RpcResponse = with(body) {
            val phase = enumValueOf<ResponsePhase>(string("phase"))
            val status = enumValueOf<ResponseStatus>(string("status"))
            val acceptedAt = optionalString("accepted_at")?.let(Instant::parse)
            val error = this["error"]?.let {
                val fields = obj("error")
                RpcError(enumValueOf(fields.string("code")), fields.string("message", allowEmpty = true),
                    fields.bool("retryable"))
            }
            require(if (phase == ResponsePhase.ACCEPTED) {
                status == ResponseStatus.ACCEPTED && acceptedAt != null && error == null
            } else {
                status != ResponseStatus.ACCEPTED && status != ResponseStatus.RUNNING &&
                    ((status == ResponseStatus.SUCCEEDED) == (error == null))
            })
            RpcResponse(uuid("request_id"), phase, status, acceptedAt,
                optionalString("started_at")?.let(Instant::parse),
                optionalString("finished_at")?.let(Instant::parse), this["result"],
                this["effect"]?.let {
                    obj("effect").also { effect ->
                        effect.bool("changed")
                        effect.string("verification")
                    }
                }, error)
        }

        fun accepted(requestId: String, at: Instant): JsonObject = buildJsonObject {
            put("request_id", requestId)
            put("phase", "ACCEPTED")
            put("status", "ACCEPTED")
            put("accepted_at", at.toString())
        }

        fun failure(
            requestId: String,
            at: Instant,
            code: RpcErrorCode,
            reason: String? = null,
        ): JsonObject = buildJsonObject {
            put("request_id", requestId)
            put("phase", "FINAL")
            put("status", when (code) {
                RpcErrorCode.RESULT_UNKNOWN -> "RESULT_UNKNOWN"
                RpcErrorCode.DEADLINE_EXCEEDED -> "EXPIRED"
                RpcErrorCode.MAX_RUNTIME_EXCEEDED, RpcErrorCode.INTERNAL_ERROR -> "FAILED"
                else -> "REJECTED"
            })
            put("finished_at", at.toString())
            putJsonObject("error") {
                put("code", code.name)
                put("message", reason ?: code.name)
                put("retryable", code == RpcErrorCode.BUSY)
            }
        }
    }
}

data class RpcEvent(
    val eventId: String,
    val eventKind: String,
    val eventSeq: Long,
    val occurredAt: Instant,
    val severity: String,
    val payload: JsonObject,
    val trace: JsonObject,
) {
    companion object {
        fun fromJson(body: JsonObject): RpcEvent = with(body) {
            RpcEvent(uuid("event_id"), string("event_kind"), number("event_seq").also { require(it >= 0) },
                instant("occurred_at"), string("severity"), obj("payload"),
                obj("trace").validateTrace("request_id", "incident_id", "reconcile_request_id"))
        }
    }
}

sealed interface RpcDecodeResult {
    data class Decoded(val envelope: RpcEnvelope) : RpcDecodeResult
    data class Error(val code: RpcErrorCode, val reason: String) : RpcDecodeResult
}

object RpcEnvelopeCodec {
    const val HARD_FRAME_LIMIT = 1024 * 1024

    private val commonFields = setOf(
        "protocol_version", "schema_version", "message_id", "type", "session_id",
        "connection_epoch", "seq", "sent_at", "body",
    )

    fun encode(envelope: RpcEnvelope): ByteArray = buildJsonObject {
        envelope.extensions.forEach { (key, value) -> put(key, value) }
        put("protocol_version", envelope.protocolVersion)
        put("schema_version", envelope.schemaVersion)
        put("message_id", envelope.messageId)
        put("type", envelope.type.wireName)
        put("session_id", envelope.sessionId)
        put("connection_epoch", envelope.connectionEpoch)
        put("seq", envelope.seq)
        put("sent_at", envelope.sentAt.toString())
        put("body", envelope.body)
    }.toString().toByteArray(Charsets.UTF_8)

    fun decode(frame: ByteArray): RpcDecodeResult {
        if (frame.size > HARD_FRAME_LIMIT) return invalid("Hard frame size limit")
        return try {
            val input = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(frame)).toString()
            RpcJsonSyntax(input).validate()
            val fields = Json.parseToJsonElement(input) as JsonObject
            val type = MessageType.entries.single { it.wireName == fields.string("type") }
            if (frame.size > type.maxBytes) return invalid("Message size limit")
            val protocol = fields.number("protocol_version")
            val schema = fields.number("schema_version")
            if (protocol != 1L || schema != 1L) {
                return RpcDecodeResult.Error(RpcErrorCode.UNSUPPORTED_VERSION, "Unsupported envelope version")
            }
            val envelope = RpcEnvelope(
                protocol.toInt(), schema.toInt(), fields.uuid("message_id"), type, fields.uuid("session_id"),
                fields.number("connection_epoch").also { require(it > 0) },
                fields.number("seq").also { require(it >= 0) }, fields.instant("sent_at"), fields.obj("body"),
                JsonObject(fields.filterKeys { it !in commonFields }),
            )
            when (type) {
                MessageType.REQUEST -> envelope.request()
                MessageType.RESPONSE -> envelope.response()
                MessageType.EVENT -> envelope.event()
            }
            RpcDecodeResult.Decoded(envelope)
        } catch (_: Exception) {
            invalid("Malformed RPC envelope")
        }
    }

    private fun invalid(reason: String) = RpcDecodeResult.Error(RpcErrorCode.INVALID_ARGUMENT, reason)
}

private fun JsonObject.obj(key: String) = getValue(key) as JsonObject

private fun JsonObject.string(key: String, allowEmpty: Boolean = false): String {
    val value = getValue(key) as JsonPrimitive
    require(value.isString && (allowEmpty || value.content.isNotBlank()))
    return value.content
}

private fun JsonObject.optionalString(key: String) = this[key]?.let { string(key) }

private fun JsonObject.uuid(key: String): String = string(key).also {
    require(UUID.fromString(it).toString().equals(it, ignoreCase = true))
}

private fun JsonObject.instant(key: String): Instant = Instant.parse(string(key))

private fun JsonObject.number(key: String): Long {
    val value = getValue(key) as JsonPrimitive
    require(!value.isString)
    return value.long
}

private fun JsonObject.bool(key: String): Boolean {
    val value = getValue(key) as JsonPrimitive
    require(!value.isString)
    return value.boolean
}

private fun JsonObject.validateTrace(vararg keys: String): JsonObject = apply {
    keys.forEach { if (it in this) uuid(it) }
}
