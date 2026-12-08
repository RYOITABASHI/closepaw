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

    @Test fun onlyAutomaticDetachedBinderChecksMayInspectWhileBusy() {
        for (refusal in CoordinatorRefusal.values()) {
            assertEquals(refusal == CoordinatorRefusal.BUSY, mayInspectBusyServer(refusal, true, true))
            assertFalse(mayInspectBusyServer(refusal, false, true))
            assertFalse(mayInspectBusyServer(refusal, true, false))
        }
    }

    @Test fun concurrentShellRequestsStartExactlyOnce() {
        assumeTrue(File("/proc/uptime").canRead())
        val prerequisites = ProcessBuilder("sh", "-c", "command -v flock").start()
        assumeTrue(prerequisites.waitFor() == 0)
        val fixture = temporary.newFolder()
        val proc = File(fixture, "proc/42").apply { mkdirs() }
        File(proc, "stat").writeText("42 (shizuku_server) S ${"0 ".repeat(18)}172\n")
        File(proc, "cmdline").writeBytes("shizuku_server\u0000".toByteArray())
        val directory = SelfRestartPlan.shellQuote(fixture.absolutePath)
        val command = ShizukuHealPlan.buildHealCommand("ai.closepaw.mcpcredential", "a".repeat(32))
            .replace("/data/local/tmp", "\$test_dir")
            .replace("/proc/\$pid/", "\$test_dir/proc/\$pid/")
            .replace(ShizukuHealPlan.RESOLVE_INSTALL_FRAGMENT, "lib=fixture")
            .replace(HealWatchdogPlan.authorization(
                "ai.closepaw.mcpcredential", HealWatchdogPlan.START_METHOD, "a".repeat(32),
            ), "true")
            .replace(ShizukuHealPlan.EXTRACTED_START_COMMAND.replace("/data/local/tmp", "\$test_dir"),
                "echo start >> \"\$test_dir/starts\"; touch \"\$test_dir/live\"; " +
                    "echo \"\$attempt 42\" > \"\$test_dir/closepaw-shizuku-launch.status\"")
            .replace("sleep 3", "sleep 1")
        val setup = """
            test_dir=$directory
            id() { echo 2000; }
            pidof() { if [ -f "§test_dir/live" ]; then echo 42; else return 1; fi; }
        """.trimIndent().replace('§', '$')
        fun dispatch() = ProcessBuilder("sh", "-c", "$setup\n$command").redirectErrorStream(true).start()
        val processes = listOf(dispatch(), dispatch())
        val outputs = processes.map { process ->
            assertTrue(process.waitFor(15, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, 0, process.exitValue())
            ShizukuHealPlan.parseStartOutcome(output)
        }
        assertEquals(1, outputs.count { it == ShizukuStartOutcome.Started(ShizukuServerIdentity.Present(42, 172)) })
        assertEquals(1, outputs.count { it == ShizukuStartOutcome.IdentityAborted })
        assertEquals(listOf("start"), File(fixture, "starts").readLines())
    }

    @Test fun generatedScriptsParseWithoutSubstitutingTheLauncher() {
        assumeTrue(File("/proc/uptime").canRead())
        val authority = "ai.closepaw.mcpcredential"
        val nonce = "a".repeat(32)
        val scripts = listOf(
            ShizukuHealPlan.buildHealCommand(authority, nonce),
            HealWatchdogPlan.launchCommand(HealWatchdogPlan.script(authority)),
            SelfRestartPlan.buildCommand(
                "ai.closepaw", AccessibilityServiceSetting.AGENT, authority = authority, permitToken = nonce,
            ),
        )
        for (script in scripts) {
            val process = ProcessBuilder("sh", "-n", "-c", script).redirectErrorStream(true).start()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(process.inputStream.bufferedReader().use { it.readText() }, 0, process.exitValue())
        }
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
        assertEquals(expected, incident.nextDeadline(expected - 1))
        assertEquals(null, incident.nextDeadline(expected))
        assertEquals(RecoveryStage.PENDING, incident.readiness)
    }

    @Test fun confirmedReplacementRequiresFirstAttemptAndUnavailableBinder() {
        assertTrue(LiveServerRebindTiming.canAccelerate(true, true, 0))
        assertFalse(LiveServerRebindTiming.canAccelerate(false, true, 0))
        assertFalse(LiveServerRebindTiming.canAccelerate(true, false, 0))
        assertFalse(LiveServerRebindTiming.canAccelerate(true, true, 1))
    }

    @Test fun confirmedReplacementRequiresOneMinuteAndTheSameServerGeneration() {
        val identity = ShizukuServerIdentity.Present(42, 172)
        val replacement = LiveServerRebindTiming.Replacement(identity, observedAtElapsedMs = 10)
        assertEquals(60_010L, replacement.deadlineElapsedMs)
        assertFalse(replacement.due(identity, 60_009, binderUnavailable = true))
        assertTrue(replacement.due(identity, 60_010, binderUnavailable = true))
        assertFalse(replacement.due(identity, 60_010, binderUnavailable = false))
        assertFalse(replacement.due(identity.copy(startTicks = 173), 60_010, binderUnavailable = true))
    }

    @Test fun acceleratedObservationDoesNotShortenTheRepeatDispatchFloor() {
        val first = 100_000_000L
        val incident = SelfRestartIncident(first).dispatched(first)
        val fastDeadline = first + LiveServerRebindTiming.CONFIRMED_REPLACEMENT_MS
        val repeatDeadline = first + LiveServerRebindTiming.REBIND_SPACING_MS
        assertEquals(first + 300_000L, repeatDeadline)
        assertEquals(SelfRestartDecision.SKIP_INTERVAL,
            SelfRestartPlan.decide(0, false, true, fastDeadline, listOf(first), incident))
        assertEquals(SelfRestartDecision.SKIP_INTERVAL,
            SelfRestartPlan.decide(0, false, true, repeatDeadline - 1, listOf(first), incident))
        assertEquals(SelfRestartDecision.DISPATCH,
            SelfRestartPlan.decide(0, false, true, repeatDeadline, listOf(first), incident))
    }

    @Test fun probeBlindWindowRequiresTwoMinutes() {
        val window = ProbeBlindRebindWindow()
        assertFalse(window.observe(10, binderUnavailable = true))
        assertFalse(window.observe(120_009, binderUnavailable = true))
        assertTrue(window.observe(120_010, binderUnavailable = true))
    }

    @Test fun restartReservationBlocksBothRebindPaths() {
        val window = ProbeBlindRebindWindow()
        val incident = ShizukuIncident(10, rebind = RecoveryStage.DEFERRED, nextRebindAtMs = 120_010)
        assertFalse(window.observe(10, binderUnavailable = true))
        val now = 120_010L
        assertTrue(window.observe(now, binderUnavailable = true))
        assertTrue(incident.restartDue(now))
        val reserved = incident.copy(recreation = RecoveryStage.DISPATCHED)
        assertFalse(reserved.restartDue(now))
        assertFalse(reserved.copy(recreation = RecoveryStage.VERIFIED).restartDue(now + SelfRestartPlan.DAY_MS))
        window.reset()
        assertFalse(window.observe(now + 30_000, binderUnavailable = true))
    }

    @Test fun successfulProbeRestartsTheBlindWindow() {
        val window = ProbeBlindRebindWindow()
        assertFalse(window.observe(0, binderUnavailable = true))
        assertFalse(window.observe(60_000, binderUnavailable = true, probeSucceeded = true))
        assertFalse(window.observe(120_000, binderUnavailable = true))
    }

    @Test fun binderRecoveryRestartsTheBlindWindow() {
        val window = ProbeBlindRebindWindow()
        assertFalse(window.observe(0, binderUnavailable = true))
        assertFalse(window.observe(60_000, binderUnavailable = false))
        assertFalse(window.observe(120_000, binderUnavailable = true))
    }

    @Test fun refusedPassClearsTheBlindWindow() {
        for (refusal in listOf(CoordinatorRefusal.STOPPED, CoordinatorRefusal.DISABLED, CoordinatorRefusal.BUSY)) {
            val window = ProbeBlindRebindWindow()
            assertFalse(window.observe(0, binderUnavailable = true))
            assertFalse(window.observe(120_000, binderUnavailable = true, refusal = refusal))
            assertFalse(window.observe(150_000, binderUnavailable = true))
        }
    }

    @Test fun exhaustedDailyBudgetDefersEvenWithoutAdb() {
        val now = 100_000_000L
        val oldest = now - 7_200_000L
        val history = List(6) { oldest + it * 600_000L }
        assertEquals(SelfRestartDecision.SKIP_BUDGET, SelfRestartPlan.decide(0, false, false, now, history, null))
        val deadline = recoveryDeadline(history, now, SelfRestartPlan.MIN_INTERVAL_MS,
            SelfRestartPlan.MAX_PER_DAY, SelfRestartPlan.DAY_MS)
        val deferred = ShizukuIncident(now, recreation = RecoveryStage.DEFERRED, nextRestartAtMs = deadline)
        assertEquals(oldest + SelfRestartPlan.DAY_MS, deferred.nextDeadline(now))
        assertFalse(deferred.restartDue(now))
        assertTrue(deferred.restartDue(deadline))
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
        val command = ShizukuHealPlan.buildHealCommand("ai.closepaw.mcpcredential", "a".repeat(32))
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
