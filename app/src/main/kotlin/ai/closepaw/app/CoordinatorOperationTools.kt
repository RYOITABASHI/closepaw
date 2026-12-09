package ai.closepaw.app

import ai.closepaw.mcp.McpTypedOpError
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Typed arguments and responses shared by the authenticated device-operation entry point.
 * Wire statuses are unchanged in shape: refusals stay `REFUSED_<REASON>` (new: REFUSED_OWNER_GONE).
 * [duplicateLive] is forwarded to [CoordinatorJournal.submit]: it must be cheap, non-blocking and
 * must not touch the journal (it runs under the journal lock). The two-argument form keeps legacy behaviour.
 */
internal class CoordinatorOperationTools(
    private val journal: CoordinatorJournal,
    private val duplicateLive: () -> Boolean,
    private val wakeCoordinator: () -> Unit,
) {
    /** Legacy form: an earlier DUPLICATE is always treated as still binding. */
    constructor(journal: CoordinatorJournal, wakeCoordinator: () -> Unit) : this(journal, { true }, wakeCoordinator)

    fun call(name: String, args: JsonObject): JsonObject {
        val id = stringArg(args, "operation_id")?.takeIf(CoordinatorJournal::validId)
            ?: invalid("operation_id must be op- followed by 20 hex digits")
        val reply = when (name) {
            APPLY -> {
                if (args.keys != setOf("operation_id", "expected_generation", "operation")) {
                    invalid("coordinator_apply requires operation_id, expected_generation, and operation")
                }
                val expected = (args["expected_generation"] as? JsonPrimitive)
                    ?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
                    ?: invalid("expected_generation must be a nonnegative integer")
                val wire = stringArg(args, "operation") ?: invalid("operation must be a string")
                val kind = CoordinatorOperationKind.entries.firstOrNull { it.wire == wire }
                if (kind == null) {
                    val existing = journal.lookup(id)
                    if (existing.record == null) invalid("Unknown coordinator operation")
                    existing.copy(refusal = CoordinatorRefusal.CONFLICT)
                } else {
                    journal.submit(id, expected, kind, duplicateLive).also {
                        if (it.refusal == null && it.record?.state == CoordinatorOperationState.ACCEPTED) {
                            wakeCoordinator()
                        }
                    }
                }
            }
            QUERY -> {
                if (args.keys != setOf("operation_id")) invalid("device_operation requires operation_id")
                journal.lookup(id)
            }
            else -> error("Unknown coordinator tool")
        }
        val record = reply.record
        val reason = reply.refusal ?: record?.reason
        return buildJsonObject {
            put("operation_id", id)
            put("generation", reply.generation)
            put("status", when {
                reason != null -> "REFUSED_${reason.name}"
                record != null -> record.wireState
                else -> "UNKNOWN"
            })
            put("found", record != null)
            put("reason", reason?.let { JsonPrimitive(it.name) } ?: JsonNull)
            if (record != null && reply.refusal == null) {
                put("operation", record.kind.wire)
                put("expected_generation", record.expectedGeneration)
            }
        }
    }

    private fun stringArg(args: JsonObject, key: String): String? =
        (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun invalid(message: String): Nothing = throw McpTypedOpError("invalid_params", message)

    companion object {
        const val APPLY = "coordinator_apply"
        const val QUERY = "device_operation"
    }
}
