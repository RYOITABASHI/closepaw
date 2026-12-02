package ai.closepaw.rpc

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design F1: the residency layer's own periodic driver. These tests pin
 * the guarantees the post-reboot fix rests on: starting is idempotent
 * across the process's entry points, the first pass runs immediately,
 * passes keep firing on schedule whether or not a connection manager
 * exists yet (the pass is what creates it), and a failing pass never
 * stops the drive.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RpcResidencyDriverTest {
    @Test
    fun startIsIdempotentAndFirstPassIsImmediate() = runTest {
        val passes = AtomicInteger(0)
        val driver = RpcResidencyDriver(intervalMs = 1_000) { passes.incrementAndGet() }

        // Every process entry point starts the driver; only the first wins.
        assertTrue(driver.ensureStarted(backgroundScope))
        assertFalse(driver.ensureStarted(backgroundScope))
        assertFalse(driver.ensureStarted(backgroundScope))

        runCurrent()
        assertEquals(1, passes.get())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, passes.get())
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(5, passes.get())

        driver.stop()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(5, passes.get())
    }

    @Test
    fun passesContinueWhileNoManagerExists() = runTest {
        // Design regression (ii), driver side: the unlock poke cannot
        // create a manager, so recovery depends on passes continuing to
        // fire while none exists — the driver must not gate, skip or
        // stop on the manager's absence. Here the pass models a sync
        // that finds nothing to create yet; the drive keeps its cadence.
        val passes = AtomicInteger(0)
        val driver = RpcResidencyDriver(intervalMs = 500) { passes.incrementAndGet() }

        assertTrue(driver.ensureStarted(backgroundScope))
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(5, passes.get())

        driver.stop()
    }

    @Test
    fun failingPassDoesNotStopTheDriver() = runTest {
        val passes = AtomicInteger(0)
        val driver = RpcResidencyDriver(intervalMs = 500) {
            if (passes.incrementAndGet() == 1) throw IllegalStateException("sync blew up")
        }

        assertTrue(driver.ensureStarted(backgroundScope))
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(4, passes.get())

        driver.stop()
    }
}
