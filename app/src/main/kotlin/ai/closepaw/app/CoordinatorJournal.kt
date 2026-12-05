package ai.closepaw.app

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal enum class CoordinatorOperationKind(val wire: String) {
    RECOVER_SHIZUKU("recover_shizuku"),
}

internal enum class CoordinatorOperationState {
    ACCEPTED, EXECUTING, COMMITTED, UNKNOWN, REFUSED,
}

internal enum class CoordinatorRefusal {
    STALE_GENERATION, CONFLICT, STOPPED, BUSY, UNAVAILABLE, NOT_NEEDED, DUPLICATE,
    COOLDOWN, UNAUTHORIZED, DISABLED,
}

internal data class CoordinatorOperation(
    val id: String,
    val expectedGeneration: Long,
    val kind: CoordinatorOperationKind,
    val state: CoordinatorOperationState = CoordinatorOperationState.ACCEPTED,
    val reason: CoordinatorRefusal? = null,
) {
    val wireState: String
        get() = reason?.let { "REFUSED_${it.name}" } ?: state.name
}

internal data class CoordinatorReply(
    val generation: Long,
    val record: CoordinatorOperation?,
    val refusal: CoordinatorRefusal? = null,
)

internal sealed interface CoordinatorWriteResult {
    data object Verified : CoordinatorWriteResult
    data object Unknown : CoordinatorWriteResult
    data class Refused(val reason: CoordinatorRefusal) : CoordinatorWriteResult
}

/**
 * Process-local owner of the durable operation queue. Callers do disk operations off the main
 * thread. The external dispatcher must use the same coordinator lock for typed and automatic work.
 */
internal class CoordinatorJournal(file: File) {
    private val path = file.toPath().toAbsolutePath()
    private val records = LinkedHashMap<String, CoordinatorOperation>()
    private var currentGeneration = 0L
    private var writeFailed = false

    val generation: Long
        @Synchronized get() = currentGeneration

    init {
        val raw = try {
            Files.readAllBytes(path).toString(Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            null
        }
        if (raw != null) {
            val snapshot = Json.parseToJsonElement(raw) as JsonObject
            currentGeneration = snapshot.getValue("generation").jsonPrimitive.long
            require(currentGeneration > 0)
            val entries = snapshot.getValue("operations") as JsonArray
            for (entry in entries) {
                val record = decode(entry as JsonObject)
                val recovered = if (record.state == CoordinatorOperationState.EXECUTING) {
                    record.copy(state = CoordinatorOperationState.UNKNOWN)
                } else {
                    record
                }
                check(records.put(recovered.id, recovered) == null)
            }
        }
        advanceGeneration()
    }

    @Synchronized
    fun advanceGeneration(): Long {
        persist(incrementGeneration())
        return currentGeneration
    }

    @Synchronized
    fun submit(id: String, expectedGeneration: Long, kind: CoordinatorOperationKind): CoordinatorReply {
        require(validId(id) && expectedGeneration >= 0)
        val previous = records[id]
        if (previous != null) {
            if (previous.kind != kind) return CoordinatorReply(currentGeneration, previous, CoordinatorRefusal.CONFLICT)
            val eligibleForRevalidation = previous.state == CoordinatorOperationState.ACCEPTED ||
                previous.reason == CoordinatorRefusal.STALE_GENERATION
            if (expectedGeneration != currentGeneration || expectedGeneration <= previous.expectedGeneration ||
                !eligibleForRevalidation
            ) {
                return CoordinatorReply(currentGeneration, previous)
            }
        }
        val accepted = CoordinatorOperation(id, expectedGeneration, kind)
        update(accepted, moveToTail = previous?.state != CoordinatorOperationState.ACCEPTED)
        return CoordinatorReply(currentGeneration, accepted)
    }

    @Synchronized
    fun lookup(id: String): CoordinatorReply = CoordinatorReply(currentGeneration, records[id])

    @Synchronized
    fun nextAccepted(): CoordinatorOperation? = records.values.firstOrNull {
        it.state == CoordinatorOperationState.ACCEPTED
    }

    /**
     * Invoke immediately before dispatch, once inventory, authorization and the other gates have
     * passed under the shell lock. No write may proceed if persistence or generation CAS fails.
     */
    @Synchronized
    fun beginWrite(id: String, persistDispatch: () -> Unit = {}): Boolean {
        if (records.values.any { it.state == CoordinatorOperationState.EXECUTING }) return false
        val next = nextAccepted() ?: return false
        if (next.id != id) return false
        if (next.expectedGeneration != currentGeneration) {
            refuse(next, CoordinatorRefusal.STALE_GENERATION)
            return false
        }
        persistDispatch()
        update(next.copy(state = CoordinatorOperationState.EXECUTING))
        return true
    }

    @Synchronized
    fun withinGeneration(expected: Long, block: () -> Unit): Boolean {
        if (expected != currentGeneration || writeFailed) return false
        block()
        return true
    }

    @Synchronized
    fun finish(id: String, result: CoordinatorWriteResult) {
        val record = records[id] ?: return
        when (result) {
            CoordinatorWriteResult.Verified -> if (record.state == CoordinatorOperationState.EXECUTING) {
                update(record.copy(state = CoordinatorOperationState.COMMITTED), incrementGeneration())
            }
            CoordinatorWriteResult.Unknown -> if (record.state == CoordinatorOperationState.EXECUTING) {
                update(record.copy(state = CoordinatorOperationState.UNKNOWN))
            }
            is CoordinatorWriteResult.Refused -> if (record.state == CoordinatorOperationState.ACCEPTED) {
                when {
                    record.expectedGeneration != currentGeneration -> refuse(record, CoordinatorRefusal.STALE_GENERATION)
                    // The caller may have observed a stale record just before a valid revalidation.
                    result.reason != CoordinatorRefusal.STALE_GENERATION -> refuse(record, result.reason)
                }
            }
        }
    }

    private fun refuse(record: CoordinatorOperation, reason: CoordinatorRefusal) {
        update(record.copy(state = CoordinatorOperationState.REFUSED, reason = reason))
    }

    private fun update(
        record: CoordinatorOperation,
        generation: Long = currentGeneration,
        moveToTail: Boolean = false,
    ) {
        val next = LinkedHashMap(records)
        if (moveToTail) next.remove(record.id)
        next[record.id] = record
        persist(generation, next)
        records.clear()
        records.putAll(next)
    }

    private fun incrementGeneration(): Long = Math.addExact(currentGeneration, 1L)

    private fun persist(generation: Long, next: Map<String, CoordinatorOperation> = records) {
        check(!writeFailed) { "Coordinator journal must be reopened after a persistence failure" }
        try {
            val snapshot = buildJsonObject {
                put("generation", generation)
                put("operations", buildJsonArray { next.values.forEach { add(encode(it)) } })
            }.toString()
            val temp = Files.createTempFile(path.parent, "coordinator-journal-", ".tmp")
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
        } catch (error: Exception) {
            writeFailed = true
            throw error
        }
        currentGeneration = generation
    }

    private fun encode(record: CoordinatorOperation): JsonObject = buildJsonObject {
        put("id", record.id)
        put("generation", record.expectedGeneration)
        put("kind", record.kind.name)
        put("state", record.wireState)
        record.reason?.let { put("reason", it.name) }
    }

    private fun decode(entry: JsonObject): CoordinatorOperation {
        val id = entry.getValue("id").jsonPrimitive.content
        val generation = entry.getValue("generation").jsonPrimitive.long
        val reason = entry["reason"]?.jsonPrimitive?.content?.let(CoordinatorRefusal::valueOf)
        val state = entry.getValue("state").jsonPrimitive.content
        require(validId(id) && generation >= 0)
        require(reason == null || state == "REFUSED_${reason.name}")
        return CoordinatorOperation(
            id = id,
            expectedGeneration = generation,
            kind = CoordinatorOperationKind.valueOf(entry.getValue("kind").jsonPrimitive.content),
            state = if (reason != null) CoordinatorOperationState.REFUSED else CoordinatorOperationState.valueOf(state),
            reason = reason,
        )
    }

    companion object {
        private val operationId = Regex("op-[0-9a-fA-F]{20}")

        private val processJournals = mutableMapOf<File, CoordinatorJournal>()

        /** Reuse the same durable owner if an in-process service is toggled off and back on. */
        @Synchronized
        fun forProcess(file: File): CoordinatorJournal =
            processJournals.getOrPut(file.absoluteFile) { CoordinatorJournal(file) }

        fun validId(value: String): Boolean = operationId.matches(value)
    }
}
