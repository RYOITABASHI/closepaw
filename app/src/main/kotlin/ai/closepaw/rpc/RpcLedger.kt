package ai.closepaw.rpc

import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** One live ledger owns a store. Calls perform synchronous I/O and belong on an I/O dispatcher. */
interface RpcLedgerStore {
    fun read(): String?
    /** Atomically replace the snapshot, throwing on failure. A failed writer must be reopened. */
    fun replace(snapshot: String)
}

class MemoryRpcLedgerStore : RpcLedgerStore {
    private var snapshot: String? = null
    @Synchronized override fun read(): String? = snapshot
    @Synchronized override fun replace(snapshot: String) { this.snapshot = snapshot }
}

/** Supply a dedicated path under an existing app-private directory. */
class FileRpcLedgerStore(path: Path) : RpcLedgerStore {
    private val path = path.toAbsolutePath()

    override fun read(): String? = try {
        String(Files.readAllBytes(path), Charsets.UTF_8)
    } catch (_: NoSuchFileException) {
        null
    }

    override fun replace(snapshot: String) {
        val temp = Files.createTempFile(path.parent, "rpc-ledger-", ".tmp")
        try {
            FileOutputStream(temp.toFile()).use {
                it.write(snapshot.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            FileChannel.open(path.parent, StandardOpenOption.READ).use { it.force(true) }
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

@Serializable
enum class ExecutionState { RECEIVED, RUNNING, FINAL }
@Serializable
enum class EffectVerification { PENDING, OBSERVED, NOT_APPLIED, UNKNOWN }

@Serializable
data class LedgerRecord(
    val deviceId: String,
    val requestId: String,
    val idempotencyKey: String?,
    val nonceHash: String?,
    val method: String,
    val paramsHash: String,
    val requestHash: String,
    val receivedAt: String,
    val retryPolicy: RetryPolicy,
    val safetyClass: SafetyClass,
    val state: ExecutionState = ExecutionState.RECEIVED,
    val finalResult: JsonObject? = null,
    val resultHash: String? = null,
    val effectVerification: EffectVerification = EffectVerification.PENDING,
    val finishedAt: String? = null,
    val finalAcknowledged: Boolean = false,
) {
    fun replay(requestId: String = this.requestId): JsonObject = when (state) {
        ExecutionState.FINAL -> finalResult?.let { body ->
            JsonObject(body + ("request_id" to JsonPrimitive(requestId)))
        } ?: RpcResponse.failure(requestId, Instant.parse(checkNotNull(finishedAt)), RpcErrorCode.RESULT_UNKNOWN)
        else -> RpcResponse.accepted(requestId, Instant.parse(receivedAt))
    }
}

sealed interface LedgerAdmission {
    data class New(val record: LedgerRecord) : LedgerAdmission
    data class Replay(val record: LedgerRecord) : LedgerAdmission
    data class Denied(val code: RpcErrorCode, val reason: String = code.name) : LedgerAdmission
}

class RpcLedger(
    private val store: RpcLedgerStore,
    certificateValidity: Duration = Duration.ofDays(90),
    recoveredAt: Instant = Instant.now(),
    verifyRecoveredEffect: (LedgerRecord) -> JsonObject? = { null },
    private val maxEntries: Int = 16_384,
) {
    @Serializable
    private data class Delivery(
        val deviceId: String,
        val requestId: String,
        val originalId: String,
        val nonceHash: String?,
        val seenAt: String,
    )

    @Serializable
    private data class Snapshot(
        val records: List<LedgerRecord> = emptyList(),
        val deliveries: List<Delivery> = emptyList(),
    )

    private val retention = maxOf(Duration.ofDays(90), certificateValidity)
    private var healthy = true
    private var snapshot = store.read()?.let { Json.decodeFromString<Snapshot>(it) } ?: Snapshot()
    private var byId = snapshot.records.associateBy { it.deviceId to it.requestId }
    private var byKey = keyIndex(snapshot)
    private var deliveryById = snapshot.deliveries.associateBy { it.deviceId to it.requestId }
    private var nonces = nonceIndex(snapshot)
    private val resumable = snapshot.records.filter {
        it.state == ExecutionState.RECEIVED && it.retryPolicy != RetryPolicy.NEVER_RETRY
    }.mapTo(mutableSetOf()) { it.deviceId to it.requestId }

    init {
        require(maxEntries > 0)
        val recovered = snapshot.records.map { record ->
            when {
                record.state == ExecutionState.RUNNING -> {
                    val verified = verifyRecoveredEffect(record)
                    terminal(record, verified ?: RpcResponse.failure(record.requestId, recoveredAt,
                        RpcErrorCode.RESULT_UNKNOWN), if (verified == null) EffectVerification.UNKNOWN
                        else EffectVerification.OBSERVED, recoveredAt)
                }
                record.state == ExecutionState.RECEIVED && record.retryPolicy == RetryPolicy.NEVER_RETRY ->
                    terminal(record, RpcResponse.failure(record.requestId, recoveredAt,
                        RpcErrorCode.RESULT_UNKNOWN), EffectVerification.NOT_APPLIED, recoveredAt)
                else -> record
            }
        }
        if (recovered != snapshot.records) save(snapshot.copy(records = recovered))
    }

    @Synchronized
    fun lookup(deviceId: String, requestId: String): LedgerRecord? {
        check(healthy)
        return byId[deviceId to requestId]
            ?: deliveryById[deviceId to requestId]?.let { byId[deviceId to it.originalId] }
    }

    /** Replay a settled duplicate independently of its execution deadline and current write lease. */
    @Synchronized
    internal fun replayIfKnown(deviceId: String, request: RpcRequest, now: Instant): LedgerAdmission? {
        check(healthy)
        val id = deviceId to request.requestId
        val previous = lookup(deviceId, request.requestId)
        if (id in resumable || previous == null) return null
        val nonceHash = digest(request.nonce)
        val nonceOwner = nonces[deviceId to nonceHash]
        if (nonceOwner != null && nonceOwner != request.requestId) {
            return LedgerAdmission.Denied(RpcErrorCode.NONCE_REPLAY, "NONCE_REPLAY: ledger_replay_nonce_owner_mismatch")
        }
        if (nonceOwner == null && !rememberDelivery(deviceId, request.requestId, previous.requestId, nonceHash, now)) {
            return LedgerAdmission.Denied(RpcErrorCode.BUSY, "BUSY: ledger_replay_delivery_capacity")
        }
        return LedgerAdmission.Replay(previous)
    }

    @Synchronized
    fun admit(deviceId: String, request: RpcRequest, desiredState: Boolean, now: Instant): LedgerAdmission {
        check(healthy)
        replayIfKnown(deviceId, request, now)?.let { return it }
        val id = deviceId to request.requestId
        val previous = lookup(deviceId, request.requestId)
        val paramsHash = digest(canonical(request.params).toString())
        val nonceHash = digest(request.nonce)
        val requestHash = digest(canonical(JsonObject(request.toJson() - "nonce" - "trace")).toString())
        val mayResume = id in resumable && previous?.requestHash == requestHash
        if (previous != null) {
            // Exact redelivery can repeat its own nonce. A fresh nonce is consumed even on replay.
            val nonceOwner = nonces[deviceId to nonceHash]
            if (nonceOwner != null && nonceOwner != request.requestId) {
                return LedgerAdmission.Denied(RpcErrorCode.NONCE_REPLAY, "NONCE_REPLAY: ledger_existing_request_nonce_owner_mismatch")
            }
            if (nonceOwner == null && !rememberDelivery(deviceId, request.requestId, previous.requestId, nonceHash, now)) {
                return LedgerAdmission.Denied(RpcErrorCode.BUSY, "BUSY: ledger_existing_request_delivery_capacity")
            }
            if (mayResume && (request.retryPolicy != RetryPolicy.SAFE_RETRY || desiredState)) {
                resumable.remove(id)
                return LedgerAdmission.New(previous)
            }
            return LedgerAdmission.Replay(previous)
        }
        if (deviceId to nonceHash in nonces) {
            return LedgerAdmission.Denied(RpcErrorCode.NONCE_REPLAY, "NONCE_REPLAY: ledger_new_request_nonce_already_used")
        }
        if (request.retryPolicy == RetryPolicy.SAFE_RETRY && !desiredState) {
            return LedgerAdmission.Denied(RpcErrorCode.POLICY_DENIED, "ledger_safe_retry_requires_desired_state")
        }
        if (request.nonce.isBlank() || (request.safety.safetyClass != SafetyClass.READ_ONLY &&
                request.idempotencyKey.isNullOrBlank())) {
            return LedgerAdmission.Denied(RpcErrorCode.INVALID_ARGUMENT, "INVALID_ARGUMENT: ledger_required_nonce_or_idempotency_key_blank")
        }
        val keyed = request.idempotencyKey?.let { byKey[deviceId to it] }
        if (keyed != null) {
            if (keyed.method != request.method || keyed.paramsHash != paramsHash) {
                return LedgerAdmission.Denied(RpcErrorCode.POLICY_DENIED, "ledger_idempotency_method_or_params_mismatch")
            }
            if (!rememberDelivery(deviceId, request.requestId, keyed.requestId, nonceHash, now)) {
                return LedgerAdmission.Denied(RpcErrorCode.BUSY, "BUSY: ledger_keyed_delivery_capacity")
            }
            return LedgerAdmission.Replay(keyed)
        }
        if (!hasCapacity()) {
            return LedgerAdmission.Denied(RpcErrorCode.BUSY, "BUSY: ledger_new_request_capacity")
        }
        val record = LedgerRecord(deviceId, request.requestId, request.idempotencyKey, nonceHash,
            request.method, paramsHash, requestHash, now.toString(), request.retryPolicy, request.safety.safetyClass)
        save(snapshot.copy(records = snapshot.records + record))
        return LedgerAdmission.New(record)
    }

    @Synchronized
    fun start(deviceId: String, requestId: String): Boolean {
        check(healthy)
        val id = deviceId to requestId
        val record = byId[id] ?: return false
        if (record.state != ExecutionState.RECEIVED || id in resumable) return false
        update(record.copy(state = ExecutionState.RUNNING))
        return true
    }

    @Synchronized
    fun finish(
        deviceId: String,
        requestId: String,
        result: JsonObject,
        verification: EffectVerification,
        now: Instant,
    ): Boolean {
        check(healthy)
        val record = byId[deviceId to requestId] ?: return false
        if (record.state == ExecutionState.FINAL) return false
        update(terminal(record, result, verification, now))
        resumable.remove(deviceId to requestId)
        return true
    }

    /** Mark a final result after the receiver confirms durable receipt. */
    @Synchronized
    fun acknowledgeFinal(deviceId: String, requestId: String): Boolean {
        val record = lookup(deviceId, requestId) ?: return false
        if (record.state != ExecutionState.FINAL) return false
        if (!record.finalAcknowledged) update(record.copy(finalAcknowledged = true))
        return true
    }

    /** Keep identifiers and result hashes as tombstones; remove old acknowledged payloads and nonce hashes. */
    @Synchronized
    fun prune(now: Instant): Int {
        check(healthy)
        val cutoff = now.minus(retention)
        var compacted = 0
        val records = snapshot.records.map {
            if (it.state != ExecutionState.FINAL || Instant.parse(checkNotNull(it.finishedAt)) > cutoff ||
                Instant.parse(it.receivedAt) > cutoff) return@map it
            val compact = it.copy(finalResult = it.finalResult.takeUnless { _ -> it.finalAcknowledged }, nonceHash = null)
            if (compact != it) compacted++
            compact
        }
        val running = records.filter { it.state == ExecutionState.RUNNING }
            .mapTo(hashSetOf()) { it.deviceId to it.requestId }
        val deliveries = snapshot.deliveries.mapNotNull {
            if (Instant.parse(it.seenAt) > cutoff || it.deviceId to it.originalId in running) return@mapNotNull it
            if (it.nonceHash != null) compacted++
            if (it.requestId == it.originalId) null else it.copy(nonceHash = null)
        }.distinctBy { Triple(it.deviceId, it.requestId, it.nonceHash) }
        val next = Snapshot(records, deliveries)
        if (next != snapshot) save(next)
        return compacted
    }

    private fun hasCapacity() = snapshot.records.size + snapshot.deliveries.size < maxEntries

    private fun rememberDelivery(
        deviceId: String,
        requestId: String,
        originalId: String,
        nonceHash: String,
        at: Instant,
    ): Boolean {
        if (!hasCapacity()) return false
        save(snapshot.copy(deliveries = snapshot.deliveries + Delivery(deviceId, requestId, originalId,
            nonceHash, at.toString())))
        return true
    }

    private fun update(record: LedgerRecord) = save(snapshot.copy(records = snapshot.records.map {
        if (it.deviceId == record.deviceId && it.requestId == record.requestId) record else it
    }))

    private fun save(next: Snapshot) {
        try {
            store.replace(Json.encodeToString(next))
        } catch (e: Exception) {
            healthy = false
            throw e
        }
        snapshot = next
        byId = next.records.associateBy { it.deviceId to it.requestId }
        byKey = keyIndex(next)
        deliveryById = next.deliveries.associateBy { it.deviceId to it.requestId }
        nonces = nonceIndex(next)
    }

    private fun keyIndex(data: Snapshot) = data.records.mapNotNull { record ->
        record.idempotencyKey?.let { (record.deviceId to it) to record }
    }.toMap()

    private fun nonceIndex(data: Snapshot) = buildMap {
        data.records.forEach { record -> record.nonceHash?.let { put(record.deviceId to it, record.requestId) } }
        data.deliveries.forEach { delivery -> delivery.nonceHash?.let { put(delivery.deviceId to it, delivery.requestId) } }
    }

    private fun terminal(record: LedgerRecord, result: JsonObject, verification: EffectVerification, now: Instant): LedgerRecord {
        val response = RpcResponse.fromJson(result)
        require(response.phase == ResponsePhase.FINAL && response.requestId == record.requestId)
        require(response.status != ResponseStatus.SUCCEEDED || record.safetyClass == SafetyClass.READ_ONLY ||
            verification == EffectVerification.OBSERVED)
        return record.copy(state = ExecutionState.FINAL, finalResult = result,
            resultHash = digest(canonical(result).toString()), effectVerification = verification, finishedAt = now.toString())
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private fun canonical(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(element.map(::canonical))
        is JsonPrimitive -> if (element.isString || element == JsonNull || element.booleanOrNull != null) {
            element
        } else {
            val normalized = try {
                BigDecimal(element.content).stripTrailingZeros().toString()
            } catch (_: ArithmeticException) {
                element.content
            } catch (_: NumberFormatException) {
                element.content
            }
            JsonUnquotedLiteral(normalized)
        }
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
