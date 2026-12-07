package ai.closepaw.util

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EventJournalTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun rotatesAndRecoversLastValidRecord() = runBlocking {
        val file = folder.root.resolve("events.jsonl")
        val journal = EventJournal(file)
        val payload = "x".repeat(40 * 1024)
        journal.append(JSONObject().put("sequence", 1).put("payload", payload)).join()
        journal.append(JSONObject().put("sequence", 2).put("payload", payload)).join()
        journal.append(JSONObject().put("sequence", 3).put("payload", payload)).join()

        val previous = folder.root.resolve("events.jsonl.1")
        assertEquals(2, JSONObject(previous.readText()).getInt("sequence"))
        assertTrue(file.length() <= 64 * 1024)
        assertEquals(3, EventJournal(file).latest()?.getInt("sequence"))

        file.appendText("{\"sequence\":")
        assertEquals(3, journal.latest()?.getInt("sequence"))
        journal.append(JSONObject().put("sequence", 4)).join()
        assertEquals(listOf(3, 4), file.readLines().map { JSONObject(it).getInt("sequence") })

        file.writeText("{\"sequence\":")
        assertEquals(2, journal.latest()?.getInt("sequence"))
    }

    @Test
    fun unavailableFileDoesNotFailCaller() = runBlocking {
        val journal = EventJournal { throw IllegalStateException("storage unavailable") }
        val write = journal.append(JSONObject().put("event", "received"))
        write.join()
        assertFalse(write.isCancelled)
        assertNull(journal.latest())
    }
}
