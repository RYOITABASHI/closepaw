package ai.closepaw.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the process-wide signal exactly once: the latch is one-way per
 * process by design, so the whole firing sequence lives in a single test.
 * No other suite reads the shared signal (gate tests use their own
 * [RpcStopAllState] instances), so raising it here cannot leak into them.
 */
class RpcStopAllSignalTest {
    @Test
    fun raiseRecordsProvenanceAndJournalsTheFiring() {
        val store = MemoryRpcLedgerStore()
        RpcStopAllSignal.installJournal(RpcStopAllJournal(store), processBoot = "pid=4242")

        RpcStopAllSignal.raise(RpcStopAllSource.MCP_OP)

        assertTrue(RpcStopAllSignal.isRaised())
        assertTrue(RpcStopAllSignal.transportStopped())
        assertEquals(RpcStopAllSource.MCP_OP, RpcStopAllSignal.raisedSource)
        assertFalse(RpcStopAllSignal.journalFailed)
        assertEquals(true, RpcStopAllSignal.state.withSnapshot { it.active })

        val entries = RpcStopAllJournal(store).entries()
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("mcp_op", entry.source)
        assertEquals("mcp_token", entry.caller)
        assertEquals("pid=4242", entry.processBoot)
        assertEquals("active", entry.resultingState)

        // Idempotent: a second firing changes nothing — the latch stays up,
        // the provenance stays with the first firing, and no second journal
        // record appears.
        RpcStopAllSignal.raise(RpcStopAllSource.OVERLAY)
        assertEquals(RpcStopAllSource.MCP_OP, RpcStopAllSignal.raisedSource)
        assertEquals(1, RpcStopAllJournal(store).entries().size)
    }

    @Test
    fun sourceWireNamesAreStable() {
        assertEquals("overlay", RpcStopAllSource.OVERLAY.wire)
        assertEquals("mcp_op", RpcStopAllSource.MCP_OP.wire)
        assertEquals("rpc_method", RpcStopAllSource.RPC_METHOD.wire)
        assertEquals("debug_broadcast", RpcStopAllSource.DEBUG_BROADCAST.wire)
    }
}
