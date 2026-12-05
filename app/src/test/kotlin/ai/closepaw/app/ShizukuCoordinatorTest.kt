package ai.closepaw.app

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShizukuCoordinatorTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun concurrentShellRequestsStartExactlyOnce() {
        assumeTrue(File("/proc/uptime").canRead())
        val prerequisites = ProcessBuilder("sh", "-c", "command -v flock").start()
        assumeTrue(prerequisites.waitFor() == 0)
        val fixture = temporary.newFolder()
        val directory = SelfRestartPlan.shellQuote(fixture.absolutePath)
        val command = ShizukuHealPlan.buildHealCommand("ai.closepaw.mcpcredential")
            .replace("/data/local/tmp", "\$test_dir")
            .replace(ShizukuInventory.PROBE_COMMAND, "if [ -f \"\$test_dir/live\" ]; then echo '42 172'; else echo ABSENT; fi")
            .replace(ShizukuHealPlan.RESOLVE_INSTALL_FRAGMENT, "lib=fixture")
            .replace(HealWatchdogPlan.startAuthorization("ai.closepaw.mcpcredential", requireActive = true), "true")
            .replace(ShizukuHealPlan.EXTRACTED_START_COMMAND.replace("/data/local/tmp", "\$test_dir"),
                "echo start >> \"\$test_dir/starts\"; touch \"\$test_dir/live\"; " +
                    "echo \"\$attempt 42\" > \"\$test_dir/closepaw-shizuku-launch.status\"")
            .replace("sleep 3", "sleep 1")
        val first = ProcessBuilder("sh", "-c", "test_dir=$directory\n$command").redirectErrorStream(true).start()
        val second = ProcessBuilder("sh", "-c", "test_dir=$directory\n$command").redirectErrorStream(true).start()
        for (process in listOf(first, second)) {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, 0, process.exitValue())
        }
        assertEquals(listOf("start"), File(fixture, "starts").readLines())
    }

    @Test fun intervalDenialKeepsIncidentOpenUntilItsAbsoluteDeadline() {
        val now = 100_000_000L
        val previous = now - 60_000
        val expected = previous + SelfRestartPlan.MIN_INTERVAL_MS
        val deadline = recoveryDeadline(listOf(previous), now, SelfRestartPlan.MIN_INTERVAL_MS, 2, SelfRestartPlan.DAY_MS)
        assertEquals(expected, deadline)
        val incident = ShizukuIncident(now).copy(nextRestartAtMs = deadline)
        assertFalse(incident.restartDue(expected - 1))
        assertTrue(incident.restartDue(expected))
        assertEquals(RecoveryStage.PENDING, incident.readiness)
    }

    @Test fun unresolvedLiveOrUnavailableInventoryCannotLaunch() {
        val live = ShizukuInventory.parse("42 172")
        assertTrue(live is ShizukuInventory.One)
        assertFalse(live == ShizukuInventory.Absent)
        assertEquals(ShizukuInventory.Unavailable, ShizukuInventory.parse("UNKNOWN"))
        assertEquals(ShizukuInventory.Unavailable, ShizukuInventory.parse("42"))
        assertEquals(ShizukuInventory.Multiple(listOf(
            ShizukuServerIdentity.Present(42, 172), ShizukuServerIdentity.Present(43, 184),
        )), ShizukuInventory.parse("42 172\n43 184"))
    }

    @Test fun shellSerializesInventoryAndWriteAndPersistsStartBeforeDispatch() {
        val command = ShizukuHealPlan.buildHealCommand("ai.closepaw.mcpcredential")
        val lock = command.indexOf("flock -n 8")
        val inventory = command.indexOf(ShizukuInventory.PROBE_COMMAND)
        val record = command.indexOf("mv -f")
        val dispatch = command.indexOf("/system/bin/app_process")
        assertTrue(lock in 0 until inventory)
        assertTrue(inventory in 0 until record)
        assertTrue(record in 0 until dispatch)
        assertTrue(command.indexOf("authorizeShizukuStart") in record until dispatch)
    }
}
