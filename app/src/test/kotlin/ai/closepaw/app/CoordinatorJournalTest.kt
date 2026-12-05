package ai.closepaw.app

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoordinatorJournalTest {
    @get:Rule val files = TemporaryFolder()

    private val firstId = "op-00000000000000000001"
    private val secondId = "op-00000000000000000002"
    private val operation = CoordinatorOperationKind.RECOVER_SHIZUKU

    @Test
    fun sameOperationNeverWritesTwiceIncludingAfterRecreation() {
        val file = files.root.resolve("journal")
        val journal = CoordinatorJournal(file)
        val initial = journal.generation
        journal.submit(firstId, initial, operation)
        assertTrue(journal.beginWrite(firstId))
        assertFalse(journal.beginWrite(firstId))
        journal.finish(firstId, CoordinatorWriteResult.Verified)
        assertEquals(initial + 1, journal.generation)

        val recreated = CoordinatorJournal(file)
        assertEquals(initial + 2, recreated.generation)
        assertEquals(CoordinatorOperationState.COMMITTED,
            recreated.submit(firstId, recreated.generation, operation).record?.state)
        assertFalse(recreated.beginWrite(firstId))
    }

    @Test
    fun generationChangeAfterAcceptanceRefusesBeforeDispatch() {
        val journal = CoordinatorJournal(files.root.resolve("journal"))
        val initial = journal.generation
        journal.submit(firstId, initial, operation)
        journal.advanceGeneration()

        assertFalse(journal.beginWrite(firstId))
        assertEquals(CoordinatorRefusal.STALE_GENERATION, journal.lookup(firstId).record?.reason)
        assertEquals(CoordinatorOperationState.ACCEPTED,
            journal.submit(firstId, journal.generation, operation).record?.state)
        assertTrue(journal.beginWrite(firstId))
    }

    @Test
    fun canRevalidateAnAcceptedOperationAtTheNewGenerationWithoutChangingQueueOrder() {
        val journal = CoordinatorJournal(files.root.resolve("journal"))
        journal.submit(firstId, journal.generation, operation)
        journal.submit(secondId, journal.generation, operation)
        journal.advanceGeneration()

        journal.submit(firstId, journal.generation, operation)
        assertEquals(firstId, journal.nextAccepted()?.id)
        assertTrue(journal.beginWrite(firstId))
    }

    @Test
    fun typedToolsRespondWithTheGenerationAndExposeTheDurableResult() {
        val journal = CoordinatorJournal(files.root.resolve("journal"))
        var wakes = 0
        val tools = CoordinatorOperationTools(journal) { wakes++ }
        val query = buildJsonObject { put("operation_id", firstId) }
        val missing = tools.call(CoordinatorOperationTools.QUERY, query)
        assertEquals(JsonPrimitive("UNKNOWN"), missing["status"])
        assertEquals(JsonPrimitive(false), missing["found"])

        val accepted = tools.call(CoordinatorOperationTools.APPLY, buildJsonObject {
            put("operation_id", firstId)
            put("expected_generation", journal.generation)
            put("operation", operation.wire)
        })
        assertEquals(JsonPrimitive("ACCEPTED"), accepted["status"])
        assertEquals(JsonPrimitive(journal.generation), accepted["generation"])
        assertEquals(1, wakes)
        val conflicting = tools.call(CoordinatorOperationTools.APPLY, buildJsonObject {
            put("operation_id", firstId)
            put("expected_generation", journal.generation)
            put("operation", "different_operation")
        })
        assertEquals(JsonPrimitive("REFUSED_CONFLICT"), conflicting["status"])
        assertEquals(JsonPrimitive("ACCEPTED"), tools.call(CoordinatorOperationTools.QUERY, query)["status"])
        assertEquals(1, wakes)

        journal.advanceGeneration()
        assertFalse(journal.beginWrite(firstId))
        val refused = tools.call(CoordinatorOperationTools.QUERY, query)
        assertEquals(JsonPrimitive("REFUSED_STALE_GENERATION"), refused["status"])
        assertEquals(JsonPrimitive("STALE_GENERATION"), refused["reason"])
        assertEquals(JsonPrimitive(journal.generation), refused["generation"])
    }

    @Test
    fun interruptedExecutionBecomesUnknownAndCannotBeRetried() {
        val file = files.root.resolve("journal")
        val journal = CoordinatorJournal(file)
        journal.submit(firstId, journal.generation, operation)
        assertTrue(journal.beginWrite(firstId))

        val recreated = CoordinatorJournal(file)
        assertEquals(CoordinatorOperationState.UNKNOWN, recreated.lookup(firstId).record?.state)
        assertEquals(CoordinatorOperationState.UNKNOWN,
            recreated.submit(firstId, recreated.generation, operation).record?.state)
        assertFalse(recreated.beginWrite(firstId))
    }

    @Test
    fun admittedOperationsAreFifoAndOnlyOneContenderCanBegin() {
        val journal = CoordinatorJournal(files.root.resolve("journal"))
        val initial = journal.generation
        journal.submit(firstId, initial, operation)
        journal.submit(secondId, initial, operation)
        assertEquals(firstId, journal.nextAccepted()?.id)
        assertFalse(journal.beginWrite(secondId))

        val pool = Executors.newFixedThreadPool(2)
        try {
            val dispatched = pool.invokeAll(List(10) { Callable { journal.beginWrite(firstId) } })
                .count { it.get() }
            assertEquals(1, dispatched)
        } finally {
            pool.shutdownNow()
        }
        assertFalse(journal.beginWrite(secondId))
        journal.finish(firstId, CoordinatorWriteResult.Verified)
        assertEquals(secondId, journal.nextAccepted()?.id)
        assertFalse(journal.beginWrite(secondId))
        assertEquals(CoordinatorRefusal.STALE_GENERATION, journal.lookup(secondId).record?.reason)
    }
}
