package ai.closepaw.rpc

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RpcStopAllJournalTest {
    private fun entry(source: String = "mcp_op", at: String = "2026-12-03T00:00:00Z") =
        RpcStopAllJournalEntry(
            occurredAt = at,
            source = source,
            caller = "mcp_token",
            processBoot = "pid=4242",
            resultingState = "active",
        )

    @Test
    fun appendsAndReadsBackAcrossInstances() {
        val store = MemoryRpcLedgerStore()
        val journal = RpcStopAllJournal(store)
        assertTrue(journal.entries().isEmpty())
        assertTrue(journal.append(entry()))
        assertTrue(journal.append(entry(source = "overlay", at = "2026-12-03T01:00:00Z")))
        // A fresh instance over the same store — the reader after the process
        // restart that released the latch — still sees both firings.
        val reopened = RpcStopAllJournal(store)
        assertEquals(listOf("mcp_op", "overlay"), reopened.entries().map { it.source })
        assertEquals("pid=4242", reopened.entries().first().processBoot)
        assertEquals("mcp_token", reopened.entries().first().caller)
        assertEquals("active", reopened.entries().first().resultingState)
    }

    @Test
    fun persistsThroughTheFileStore() {
        val dir = Files.createTempDirectory("stop-all-journal")
        val path = dir.resolve("stop_all_journal.json")
        val journal = RpcStopAllJournal(FileRpcLedgerStore(path))
        assertTrue(journal.append(entry()))
        val reopened = RpcStopAllJournal(FileRpcLedgerStore(path))
        assertEquals(listOf(entry()), reopened.entries())
    }

    @Test
    fun appendReportsFailureWhenTheStoreFails() {
        val failing = object : RpcLedgerStore {
            override fun read(): String? = null
            override fun replace(snapshot: String) {
                throw IllegalStateException("disk gone")
            }
        }
        assertFalse(RpcStopAllJournal(failing).append(entry()))
    }

    @Test
    fun keepsOnlyTheMostRecentEntries() {
        val journal = RpcStopAllJournal(MemoryRpcLedgerStore(), maxEntries = 2)
        journal.append(entry(at = "2026-12-03T00:00:00Z"))
        journal.append(entry(at = "2026-12-03T01:00:00Z"))
        journal.append(entry(at = "2026-12-03T02:00:00Z"))
        assertEquals(
            listOf("2026-12-03T01:00:00Z", "2026-12-03T02:00:00Z"),
            journal.entries().map { it.occurredAt },
        )
    }
}
