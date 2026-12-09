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
import kotlinx.serialization.json.booleanOrNull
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

    /** The ClosePaw process (epoch) that accepted the request is gone; discarded, never blocking. */
    OWNER_GONE,
}

/**
 * Identity of a ClosePaw process: `"<pid>:<startTicks>"`, startTicks being field 22 of
 * /proc/<pid>/stat. A recycled pid has different start ticks, so liveness is exact.
 */
internal object ProcessEpoch {
    private val epoch = Regex("([1-9][0-9]*):([0-9]+)")

    fun format(pid: Int, startTicks: Long): String = "$pid:$startTicks"

    fun parse(value: String): Pair<Int, Long>? {
        val match = epoch.matchEntire(value) ?: return null
        val pid = match.groupValues[1].toIntOrNull() ?: return null
        val ticks = match.groupValues[2].toLongOrNull() ?: return null
        return pid to ticks
    }

    /** Field 22 (starttime) of a stat line. The comm field may contain spaces and ')'. */
    fun startTicks(stat: String): Long? {
        val rest = stat.substringAfterLast(") ", missingDelimiterValue = "").trim()
        if (rest.isEmpty()) return null
        return rest.split(whitespace).getOrNull(19)?.toLongOrNull()?.takeIf { it >= 0 }
    }

    /** Epoch of the process that produced [stat] (e.g. the content of /proc/self/stat). */
    fun fromStat(stat: String): String? {
        val pid = stat.substringBefore(' ').trim().toIntOrNull()?.takeIf { it > 0 } ?: return null
        return format(pid, startTicks(stat) ?: return null)
    }

    /** Alive iff the pid exists, is not a zombie/dead, and has the recorded start ticks. */
    fun isAlive(value: String, readStat: (Int) -> String?): Boolean {
        val (pid, ticks) = parse(value) ?: return false
        val stat = readStat(pid) ?: return false
        if (fromStat(stat) != format(pid, ticks)) return false
        val state = stat.substringAfterLast(") ", missingDelimiterValue = "").trim().take(1)
        return state != "Z" && state != "X"
    }

    fun procStat(pid: Int): String? = try {
        File("/proc/$pid/stat").readText()
    } catch (_: Exception) {
        null
    }

    /** This process's epoch, or null where /proc is unreadable (journal then runs ownerless). */
    fun current(): String? = try {
        fromStat(File("/proc/self/stat").readText())
    } catch (_: Exception) {
        null
    }

    private val whitespace = Regex("\\s+")
}

internal data class CoordinatorOperation(
    val id: String,
    val expectedGeneration: Long,
    val kind: CoordinatorOperationKind,
    val state: CoordinatorOperationState = CoordinatorOperationState.ACCEPTED,
    val reason: CoordinatorRefusal? = null,
    /** Epoch of the ClosePaw process that accepted this record; null for pre-epoch records. */
    val owner: String? = null,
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
 *
 * [ownerEpoch] is the epoch of this process (see [ProcessEpoch]); every record it accepts carries
 * it. ACCEPTED records owned by another, dead epoch are discarded as REFUSED_OWNER_GONE on open and
 * before every dispatch decision, so a request whose owner died can never jam later ones. With a
 * null [ownerEpoch] (tests, unreadable /proc) records are ownerless and legacy behaviour is kept.
 * [isOwnerAlive] is only consulted for foreign epochs and must not call back into this journal.
 * [onOwnerGone] receives each discarded record (after it is durable) for heal-journal evidence; it
 * runs under the journal lock (and from the constructor on open) and must not touch the journal.
 */
internal class CoordinatorJournal(
    file: File,
    private val ownerEpoch: String? = null,
    private val onOwnerGone: (CoordinatorOperation) -> Unit = {},
    private val isOwnerAlive: (String) -> Boolean = { true },
) {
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
        // Discarded in the same write that advances the generation (one durable snapshot).
        val discarded = orphans(onOpen = true)
        discarded.forEach { records[it.id] = it }
        advanceGeneration()
        reportDiscarded(discarded)
    }

    private fun reportDiscarded(discarded: List<CoordinatorOperation>) {
        for (record in discarded) {
            try {
                onOwnerGone(record)
            } catch (_: Exception) {
                // Evidence only; never let reporting affect the durable queue.
            }
        }
    }

    /**
     * ACCEPTED records whose owner is gone become REFUSED_OWNER_GONE; foreign EXECUTING records
     * whose owner is gone become UNKNOWN (never retried), exactly as on reopen. On open, ownerless
     * (pre-epoch) records necessarily predate this process and count as gone when we have an epoch.
     */
    private fun orphans(onOpen: Boolean): List<CoordinatorOperation> {
        if (ownerEpoch == null) return emptyList()
        val verdicts = HashMap<String, Boolean>()
        fun gone(record: CoordinatorOperation): Boolean {
            val owner = record.owner ?: return onOpen
            if (owner == ownerEpoch) return false
            return !verdicts.getOrPut(owner) { isOwnerAlive(owner) }
        }
        val replacements = ArrayList<CoordinatorOperation>()
        for (record in records.values) {
            replacements += when {
                record.state == CoordinatorOperationState.ACCEPTED && gone(record) ->
                    record.copy(state = CoordinatorOperationState.REFUSED, reason = CoordinatorRefusal.OWNER_GONE)
                record.state == CoordinatorOperationState.EXECUTING && gone(record) ->
                    record.copy(state = CoordinatorOperationState.UNKNOWN)
                else -> continue
            }
        }
        return replacements
    }

    /** Persist-then-swap, like [update]: memory never runs ahead of the durable snapshot. */
    private fun sweepOrphans() {
        val discarded = orphans(onOpen = false)
        if (discarded.isEmpty()) return
        val next = LinkedHashMap(records)
        discarded.forEach { next[it.id] = it }
        persist(currentGeneration, next)
        records.clear()
        records.putAll(next)
        reportDiscarded(discarded)
    }

    @Synchronized
    fun advanceGeneration(): Long {
        persist(incrementGeneration())
        return currentGeneration
    }

    /**
     * [duplicateLive] reports whether the recorded DUPLICATE adjudication still binds (≥2 of its
     * identities alive in the current inventory). It is consulted only when this id was refused
     * DUPLICATE; when it says false, the id may be resubmitted at the SAME generation. Accepting
     * only re-queues: the dispatcher re-adjudicates against a fresh inventory before any write.
     * A record refused OWNER_GONE may likewise be resubmitted at the same generation. A new id
     * is never refused here because of an earlier DUPLICATE.
     */
    @Synchronized
    fun submit(
        id: String,
        expectedGeneration: Long,
        kind: CoordinatorOperationKind,
        duplicateLive: () -> Boolean = { true },
    ): CoordinatorReply {
        require(validId(id) && expectedGeneration >= 0)
        sweepOrphans()
        val previous = records[id]
        if (previous != null) {
            if (previous.kind != kind) return CoordinatorReply(currentGeneration, previous, CoordinatorRefusal.CONFLICT)
            val sameGenerationAllowed = when (previous.reason) {
                CoordinatorRefusal.OWNER_GONE -> true
                CoordinatorRefusal.DUPLICATE -> !duplicateLive()
                else -> false
            }
            val eligibleForRevalidation = previous.state == CoordinatorOperationState.ACCEPTED ||
                previous.reason == CoordinatorRefusal.STALE_GENERATION || sameGenerationAllowed
            val generationAdvanced = expectedGeneration > previous.expectedGeneration ||
                (sameGenerationAllowed && expectedGeneration == previous.expectedGeneration)
            if (expectedGeneration != currentGeneration || !generationAdvanced || !eligibleForRevalidation) {
                return CoordinatorReply(currentGeneration, previous)
            }
        }
        val accepted = CoordinatorOperation(id, expectedGeneration, kind, owner = ownerEpoch)
        update(accepted, moveToTail = previous?.state != CoordinatorOperationState.ACCEPTED)
        return CoordinatorReply(currentGeneration, accepted)
    }

    @Synchronized
    fun lookup(id: String): CoordinatorReply = CoordinatorReply(currentGeneration, records[id])

    @Synchronized
    fun nextAccepted(): CoordinatorOperation? {
        sweepOrphans()
        return records.values.firstOrNull { it.state == CoordinatorOperationState.ACCEPTED }
    }

    /**
     * Invoke immediately before dispatch, once inventory, authorization and the other gates have
     * passed under the shell lock. No write may proceed if persistence or generation CAS fails.
     */
    @Synchronized
    fun beginWrite(id: String, persistDispatch: () -> Unit = {}): Boolean {
        sweepOrphans()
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
        // OWNER_GONE is stored as STALE_GENERATION + "ownerGone" so a rolled-back build (which
        // rejects unknown reasons) still opens the journal; both are terminal for that generation.
        val stored = if (record.reason == CoordinatorRefusal.OWNER_GONE) {
            record.copy(reason = CoordinatorRefusal.STALE_GENERATION)
        } else {
            record
        }
        put("id", stored.id)
        put("generation", stored.expectedGeneration)
        put("kind", stored.kind.name)
        put("state", stored.wireState)
        stored.reason?.let { put("reason", it.name) }
        if (record.reason == CoordinatorRefusal.OWNER_GONE) put("ownerGone", true)
        record.owner?.let { put("owner", it) }
    }

    private fun decode(entry: JsonObject): CoordinatorOperation {
        val id = entry.getValue("id").jsonPrimitive.content
        val generation = entry.getValue("generation").jsonPrimitive.long
        val storedReason = entry["reason"]?.jsonPrimitive?.content?.let(CoordinatorRefusal::valueOf)
        val state = entry.getValue("state").jsonPrimitive.content
        require(validId(id) && generation >= 0)
        require(storedReason == null || state == "REFUSED_${storedReason.name}")
        val ownerGone = entry["ownerGone"]?.jsonPrimitive?.booleanOrNull == true
        val reason = if (ownerGone && storedReason == CoordinatorRefusal.STALE_GENERATION) {
            CoordinatorRefusal.OWNER_GONE
        } else {
            storedReason
        }
        return CoordinatorOperation(
            id = id,
            expectedGeneration = generation,
            kind = CoordinatorOperationKind.valueOf(entry.getValue("kind").jsonPrimitive.content),
            state = if (reason != null) CoordinatorOperationState.REFUSED else CoordinatorOperationState.valueOf(state),
            reason = reason,
            // Absent in pre-epoch journals: decodes as ownerless.
            owner = entry["owner"]?.jsonPrimitive?.content?.takeIf { ProcessEpoch.parse(it) != null },
        )
    }

    companion object {
        private val operationId = Regex("op-[0-9a-fA-F]{20}")

        private val processJournals = mutableMapOf<File, CoordinatorJournal>()

        /** Reuse the same durable owner if an in-process service is toggled off and back on. */
        @Synchronized
        fun forProcess(
            file: File,
            ownerEpoch: String? = null,
            onOwnerGone: (CoordinatorOperation) -> Unit = {},
            isOwnerAlive: (String) -> Boolean = { true },
        ): CoordinatorJournal = processJournals.getOrPut(file.absoluteFile) {
            CoordinatorJournal(file, ownerEpoch, onOwnerGone, isOwnerAlive)
        }

        fun validId(value: String): Boolean = operationId.matches(value)
    }
}
