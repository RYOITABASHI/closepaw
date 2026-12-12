package ai.closepaw.adb

import ai.closepaw.app.SelfRestartDecision
import ai.closepaw.app.SelfRestartPlan
import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAdbHoldTest {
    @Test
    fun heldChannelSkipsReconnectAndStillFeedsRealAdbStateToTheRestartDecision() = runTest {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every { context.getSharedPreferences("closepaw-adb-channel", Context.MODE_PRIVATE) } returns mockk()
        val channel = AdbShellChannel(context)
        // Install only the in-memory latch. No real transport or Android services are needed.
        channel.withDrillHold { hold, _ -> hold.begin(1_000) }

        assertTrue(channel.isDrillHeld())
        assertFalse(channel.reconnectClient { error("Hold must precede the drop callback") })
        assertFalse(channel.connect(5555))
        assertFalse(channel.connectAuto())
        assertFalse(channel.connectKnownPorts())
        assertFalse(channel.rediscover())
        assertEquals(0L, channel.connectionGeneration)
        assertEquals(
            SelfRestartDecision.SKIP_ADB,
            SelfRestartPlan.decide(0, false, channel.isConnected(), 1_000, emptyList(), null),
        )
    }

    @Test
    fun coordinatorHoldBlocksReconnectUntilReleased() {
        var elapsed = 1_000L
        val hold = LocalAdbHold(mockk()) { elapsed }
        val trial = hold.begin(elapsed, windowManifestId = "window")
        trial.markDropped(elapsed)

        elapsed += 600_000
        assertTrue(hold.blocksReconnect())
        assertTrue(hold.clear(trial))
        assertFalse(hold.blocksReconnect())
    }

    @Test
    fun expiryIsMeasuredFromDropAndCannotBeExtendedByAnotherArm() {
        var elapsed = 1_000L
        val hold = LocalAdbHold(mockk()) { elapsed }
        val trial = hold.begin(elapsed)
        elapsed += 2_000
        trial.markDropped(elapsed)
        assertEquals(303_000L, trial.expiresAt)
        assertTrue(runCatching { hold.begin(elapsed) }.exceptionOrNull() is IllegalStateException)
        elapsed = 302_999
        assertTrue(hold.blocksReconnect())
        elapsed++
        assertFalse(hold.blocksReconnect())
        assertTrue(hold.clear(trial))
        assertFalse(hold.blocksReconnect())
    }
}
