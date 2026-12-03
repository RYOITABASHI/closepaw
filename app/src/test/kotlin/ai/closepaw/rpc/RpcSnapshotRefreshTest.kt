package ai.closepaw.rpc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RpcSnapshotRefreshTest {

    @Test
    fun refreshesEveryIntervalWhileIdle() = runTest {
        var calls = 0
        val job = launch { RpcSnapshotRefresh.loop(1_000L) { calls++ } }
        runCurrent()
        assertEquals("no refresh before the first period elapses", 0, calls)
        advanceTimeBy(1_001L)
        assertEquals(1, calls)
        advanceTimeBy(3_000L)
        assertEquals(4, calls)
        job.cancel()
    }

    @Test
    fun aFailingRefreshDoesNotEndTheLoop() = runTest {
        var calls = 0
        val job = launch {
            RpcSnapshotRefresh.loop(1_000L) {
                calls++
                if (calls == 1) error("snapshot read failed")
            }
        }
        advanceTimeBy(3_001L)
        assertEquals(3, calls)
        job.cancel()
    }

    @Test
    fun cancellationStopsTheLoop() = runTest {
        var calls = 0
        val job = launch { RpcSnapshotRefresh.loop(1_000L) { calls++ } }
        advanceTimeBy(2_001L)
        job.cancel()
        advanceTimeBy(10_000L)
        assertEquals(2, calls)
        assertTrue(job.isCancelled)
    }

    /**
     * The field defect: a value read at welcome (DEGRADED) must not survive
     * once the device reports a transition (AUTHENTICATED); with the loop,
     * the shared state a heartbeat reads follows the device within one period.
     */
    @Test
    fun aTransitionReachesTheHeartbeatStateWithinOnePeriod() = runTest {
        var deviceState = RpcAdbStatus.DEGRADED
        var reported = deviceState // what the heartbeat would carry
        val job = launch { RpcSnapshotRefresh.loop(RpcSnapshotRefresh.INTERVAL_MS) { reported = deviceState } }
        advanceTimeBy(RpcSnapshotRefresh.INTERVAL_MS + 1)
        assertEquals(RpcAdbStatus.DEGRADED, reported)
        deviceState = RpcAdbStatus.AUTHENTICATED
        advanceTimeBy(RpcSnapshotRefresh.INTERVAL_MS)
        assertEquals(RpcAdbStatus.AUTHENTICATED, reported)
        job.cancel()
    }

    @Test
    fun everyHeartbeatCarriesStateFresherThanTheShortestHeartbeatGap() {
        // RpcTiming.heartbeat() is 40.5–49.5 s; the refresh period must sit well inside it.
        assertTrue(RpcSnapshotRefresh.INTERVAL_MS < RpcTiming.heartbeat { 0L })
    }
}
