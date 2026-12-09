package ai.closepaw.app

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoordinatorEpochTest {
    @get:Rule val files = TemporaryFolder()

    private val firstId = "op-c0ffee00000000000002"
    private val secondId = "op-c0ffee00000000000004"
    private val operation = CoordinatorOperationKind.RECOVER_SHIZUKU
    private val previousProcess = "4100:7000"
    private val currentProcess = "5200:9100"

    private fun journal(name: String = "journal", alive: (String) -> Boolean = { it == currentProcess }) =
        CoordinatorJournal(files.root.resolve(name), currentProcess, isOwnerAlive = alive)

    @Test
    fun acceptedRecordOfDeadOwnerIsDiscardedOnOpenAndNeverBlocks() {
        val file = files.root.resolve("journal")
        val previous = CoordinatorJournal(file, previousProcess) { true }
        previous.submit(firstId, previous.generation, operation)
        assertEquals(previousProcess, previous.lookup(firstId).record?.owner)

        val reopened = CoordinatorJournal(file, currentProcess) { it == currentProcess }
        val discarded = reopened.lookup(firstId).record
        assertEquals(CoordinatorOperationState.REFUSED, discarded?.state)
        assertEquals(CoordinatorRefusal.OWNER_GONE, discarded?.reason)
        assertEquals("REFUSED_OWNER_GONE", discarded?.wireState)
        assertNull(reopened.nextAccepted())

        val later = reopened.submit(secondId, reopened.generation, operation).record
        assertEquals(CoordinatorOperationState.ACCEPTED, later?.state)
        assertEquals(currentProcess, later?.owner)
        assertEquals(secondId, reopened.nextAccepted()?.id)
        assertTrue(reopened.beginWrite(secondId))
    }

    @Test
    fun eachDiscardIsReportedOnceForTheHealJournal() {
        val file = files.root.resolve("journal")
        val previous = CoordinatorJournal(file, previousProcess) { true }
        previous.submit(firstId, previous.generation, operation)
        val reported = mutableListOf<CoordinatorOperation>()
        val reopened = CoordinatorJournal(file, currentProcess, onOwnerGone = { reported += it },
            isOwnerAlive = { it == currentProcess })
        assertEquals(listOf(firstId), reported.map { it.id })
        assertEquals(previousProcess, reported.single().owner)
        assertEquals(CoordinatorRefusal.OWNER_GONE, reported.single().reason)
        reopened.nextAccepted()
        reopened.submit(secondId, reopened.generation, operation)
        assertEquals(1, reported.size)

        // Already-discarded records are not reported again by a later process.
        CoordinatorJournal(file, "6300:1", onOwnerGone = { reported += it }, isOwnerAlive = { false })
        assertEquals(listOf(firstId, secondId), reported.map { it.id })
    }

    @Test
    fun acceptedRecordOfLiveOwnerIsKept() {
        val file = files.root.resolve("journal")
        val previous = CoordinatorJournal(file, previousProcess) { true }
        previous.submit(firstId, previous.generation, operation)

        val reopened = CoordinatorJournal(file, currentProcess) { true }
        val kept = reopened.lookup(firstId).record
        assertEquals(CoordinatorOperationState.ACCEPTED, kept?.state)
        assertNull(kept?.reason)
        assertEquals(previousProcess, kept?.owner)
    }

    @Test
    fun ownerDeathAfterOpenIsDiscardedBeforeDispatchAndPersisted() {
        val file = files.root.resolve("journal")
        val previous = CoordinatorJournal(file, previousProcess) { true }
        previous.submit(firstId, previous.generation, operation)
        val living = mutableSetOf(previousProcess, currentProcess)
        val reopened = CoordinatorJournal(file, currentProcess) { it in living }
        reopened.submit(secondId, reopened.generation, operation)
        assertEquals(firstId, reopened.nextAccepted()?.id)

        living.remove(previousProcess)
        assertEquals(secondId, reopened.nextAccepted()?.id)
        assertEquals(CoordinatorRefusal.OWNER_GONE, reopened.lookup(firstId).record?.reason)
        assertTrue(reopened.beginWrite(secondId))

        val raw = file.readText()
        assertTrue(raw, raw.contains("\"ownerGone\":true"))
        // Stored as a reason every earlier build can decode (rollback safety).
        assertFalse(raw, raw.contains("OWNER_GONE"))
        val third = CoordinatorJournal(file, "6300:1") { false }
        assertEquals(CoordinatorRefusal.OWNER_GONE, third.lookup(firstId).record?.reason)
    }

    @Test
    fun ownerGoneRecordMayBeResubmittedAtTheCurrentGeneration() {
        val file = files.root.resolve("journal")
        val previous = CoordinatorJournal(file, previousProcess) { true }
        previous.submit(firstId, previous.generation, operation)
        val reopened = CoordinatorJournal(file, currentProcess) { it == currentProcess }
        val generation = reopened.generation
        val retried = reopened.submit(firstId, generation, operation).record
        assertEquals(CoordinatorOperationState.ACCEPTED, retried?.state)
        assertEquals(currentProcess, retried?.owner)
        assertTrue(reopened.beginWrite(firstId))
    }

    @Test
    fun duplicateRefusalIsRevalidatedAtTheSameGenerationOnlyWhenNoLongerLive() {
        val journal = journal()
        val generation = journal.generation
        journal.submit(firstId, generation, operation)
        journal.finish(firstId, CoordinatorWriteResult.Refused(CoordinatorRefusal.DUPLICATE))
        assertEquals(CoordinatorRefusal.DUPLICATE, journal.lookup(firstId).record?.reason)

        val stillLive = journal.submit(firstId, generation, operation) { true }.record
        assertEquals(CoordinatorRefusal.DUPLICATE, stillLive?.reason)
        assertNull(journal.nextAccepted())
        // The legacy default treats an earlier DUPLICATE as binding.
        assertEquals(CoordinatorRefusal.DUPLICATE, journal.submit(firstId, generation, operation).record?.reason)

        var consulted = 0
        val revalidated = journal.submit(firstId, generation, operation) { consulted++; false }.record
        assertEquals(1, consulted)
        assertEquals(CoordinatorOperationState.ACCEPTED, revalidated?.state)
        assertNull(revalidated?.reason)
        assertEquals(currentProcess, revalidated?.owner)
        assertEquals(firstId, journal.nextAccepted()?.id)
        assertTrue(journal.beginWrite(firstId))
    }

    @Test
    fun duplicateRevalidationStillRequiresTheCurrentGeneration() {
        val journal = journal()
        val generation = journal.generation
        journal.submit(firstId, generation, operation)
        journal.finish(firstId, CoordinatorWriteResult.Refused(CoordinatorRefusal.DUPLICATE))
        journal.advanceGeneration()

        val stale = journal.submit(firstId, generation, operation) { false }.record
        assertEquals(CoordinatorRefusal.DUPLICATE, stale?.reason)
        val current = journal.submit(firstId, journal.generation, operation) { false }.record
        assertEquals(CoordinatorOperationState.ACCEPTED, current?.state)
    }

    @Test
    fun otherRefusalsAreNotReopenedAtTheSameGeneration() {
        val journal = journal()
        val generation = journal.generation
        journal.submit(firstId, generation, operation)
        journal.finish(firstId, CoordinatorWriteResult.Refused(CoordinatorRefusal.COOLDOWN))
        val again = journal.submit(firstId, generation, operation) { false }.record
        assertEquals(CoordinatorRefusal.COOLDOWN, again?.reason)
    }

    @Test
    fun newIdAtTheSameGenerationIsAcceptedAfterAnEarlierDuplicate() {
        val journal = journal()
        val generation = journal.generation
        journal.submit(firstId, generation, operation)
        journal.finish(firstId, CoordinatorWriteResult.Refused(CoordinatorRefusal.DUPLICATE))

        // Even with the adjudication still considered live, a new id is queued, not refused:
        // only the dispatcher's fresh-inventory adjudication may refuse it.
        val second = journal.submit(secondId, generation, operation) { true }
        assertNull(second.refusal)
        assertEquals(CoordinatorOperationState.ACCEPTED, second.record?.state)
        assertEquals(secondId, journal.nextAccepted()?.id)
        assertTrue(journal.beginWrite(secondId))
    }

    @Test
    fun oldFormatJournalDecodesAsOwnerless() {
        val file = files.root.resolve("journal")
        file.writeText(
            """{"generation":147,"operations":[""" +
                """{"id":"op-c0ffee00000000000001","generation":146,"kind":"RECOVER_SHIZUKU","state":"COMMITTED"},""" +
                """{"id":"$firstId","generation":147,"kind":"RECOVER_SHIZUKU","state":"REFUSED_DUPLICATE","reason":"DUPLICATE"},""" +
                """{"id":"$secondId","generation":147,"kind":"RECOVER_SHIZUKU","state":"ACCEPTED"}]}""",
        )
        // Without an epoch (legacy wiring) the ownerless ACCEPTED record is kept as before.
        val legacy = CoordinatorJournal(file)
        assertEquals(148L, legacy.generation)
        assertEquals(CoordinatorOperationState.COMMITTED, legacy.lookup("op-c0ffee00000000000001").record?.state)
        assertEquals(CoordinatorRefusal.DUPLICATE, legacy.lookup(firstId).record?.reason)
        assertNull(legacy.lookup(firstId).record?.owner)
        assertEquals(CoordinatorOperationState.ACCEPTED, legacy.lookup(secondId).record?.state)

        file.writeText(
            """{"generation":147,"operations":[""" +
                """{"id":"$secondId","generation":147,"kind":"RECOVER_SHIZUKU","state":"ACCEPTED"}]}""",
        )
        // With an epoch, an ownerless ACCEPTED record necessarily predates this process.
        val epoch = CoordinatorJournal(file, currentProcess) { true }
        assertEquals(CoordinatorRefusal.OWNER_GONE, epoch.lookup(secondId).record?.reason)
        assertNull(epoch.nextAccepted())
    }

    @Test
    fun typedToolsReportOwnerGoneAndForwardDuplicateLiveness() {
        val file = files.root.resolve("journal")
        val previous = CoordinatorJournal(file, previousProcess) { true }
        previous.submit(firstId, previous.generation, operation)
        val reopened = CoordinatorJournal(file, currentProcess) { it == currentProcess }
        var live = true
        val tools = CoordinatorOperationTools(reopened, { live }) {}
        val queried = tools.call(CoordinatorOperationTools.QUERY, buildJsonObject { put("operation_id", firstId) })
        assertEquals(JsonPrimitive("REFUSED_OWNER_GONE"), queried["status"])
        assertEquals(JsonPrimitive("OWNER_GONE"), queried["reason"])

        val generation = reopened.generation
        reopened.submit(secondId, generation, operation)
        reopened.finish(secondId, CoordinatorWriteResult.Refused(CoordinatorRefusal.DUPLICATE))
        fun apply() = tools.call(CoordinatorOperationTools.APPLY, buildJsonObject {
            put("operation_id", secondId)
            put("expected_generation", generation)
            put("operation", operation.wire)
        })
        assertEquals(JsonPrimitive("REFUSED_DUPLICATE"), apply()["status"])
        live = false
        assertEquals(JsonPrimitive("ACCEPTED"), apply()["status"])
    }

    @Test
    fun processEpochReadsStartTicksAndDetectsRecycledPids() {
        // Field 22 after a comm containing spaces and ')'.
        val stat = "5200 (ai.closepaw) x) S ${(4..21).joinToString(" ")} 9100 23 24\n"
        assertEquals(9100L, ProcessEpoch.startTicks(stat))
        assertEquals("5200:9100", ProcessEpoch.fromStat(stat))
        assertTrue(ProcessEpoch.isAlive("5200:9100") { if (it == 5200) stat else null })
        assertFalse(ProcessEpoch.isAlive("5200:9099") { if (it == 5200) stat else null })
        assertFalse(ProcessEpoch.isAlive("5200:9100") { null })
        assertFalse(ProcessEpoch.isAlive("5200:9100") { stat.replace(") S ", ") Z ") })
        assertFalse(ProcessEpoch.isAlive("garbage") { stat })
        assertNull(ProcessEpoch.parse("0:1"))
        assertEquals(5200 to 9100L, ProcessEpoch.parse("5200:9100"))
    }
}
