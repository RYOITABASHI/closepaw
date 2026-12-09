package ai.closepaw.app

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Item 2: the atomic start → stability → re-accept → regeneration sequence. Shell fixtures follow
 * ShizukuCoordinatorTest: /data/local/tmp and /proc are redirected into a temp dir, the provider
 * authorizations are replaced by `true`/`false`, the server start by a fixture writer, and
 * am/settings/pidof/id/logcat are shell functions that only write to a log.
 */
class AtomicRecoveryPlanTest {
    @get:Rule val temporary = TemporaryFolder()

    private val authority = "ai.closepaw.mcpcredential"
    private val startToken = "a".repeat(32)
    private val restartToken = "b".repeat(32)
    private val attemptId = "0123456789abcdef"
    private val aliases = listOf(AccessibilityServiceSetting.AGENT_SHORT)

    private fun atomicScript(interval: Int = 1) = AtomicRecoveryPlan.script(
        attemptId, "ai.closepaw", AccessibilityServiceSetting.AGENT, aliases, authority, startToken, restartToken,
        stabilityIntervalS = interval,
    )

    private fun lockedRestartScript(expected: ShizukuServerIdentity.Present? = null) =
        AtomicRecoveryPlan.lockedSelfRestartScript(
            attemptId, "ai.closepaw", AccessibilityServiceSetting.AGENT, aliases, authority, restartToken, expected,
        )

    /** Named live servers in the fixture's /proc (pid to start ticks), visible to `cp_server_pids`. */
    private fun liveServers(dir: File, vararg servers: Pair<Int, Long>) {
        for ((pid, ticks) in servers) {
            File(dir, "proc/$pid").mkdirs()
            File(dir, "proc/$pid/stat").writeText("$pid (shizuku_server) S" + " 0".repeat(18) + " $ticks\n")
            File(dir, "proc/$pid/cmdline").writeText("shizuku_server\u0000")
        }
        File(dir, "live").writeText(servers.joinToString("") { "${it.first}\n" })
    }

    private val startAuthorization =
        HealWatchdogPlan.authorization(authority, HealWatchdogPlan.START_METHOD, startToken)
    private val restartAuthorization =
        HealWatchdogPlan.authorization(authority, HealWatchdogPlan.RESTART_METHOD, restartToken)

    private fun transform(script: String, startOk: Boolean = true, restartOk: Boolean = true): String {
        // Every substituted fragment must really be present, or the fixture would run real commands.
        assertTrue(restartAuthorization in script)
        if (startAuthorization in script) {
            for (fragment in listOf(ShizukuHealPlan.EXTRACTED_START_COMMAND, ShizukuHealPlan.RESOLVE_INSTALL_FRAGMENT,
                BinderReacceptPlan.shellAttachedCheck(authority))) {
                assertTrue(fragment.take(60), fragment in script)
            }
        } else {
            assertFalse(ShizukuHealPlan.EXTRACTED_START_COMMAND in script)
        }
        return script
            .replace(ShizukuHealPlan.EXTRACTED_START_COMMAND, "echo start >> \"\$test_dir/log\"; fixture_start")
            .replace(ShizukuHealPlan.RESOLVE_INSTALL_FRAGMENT, "cp=/data/app/fixture; lib=fixture")
            .replace(startAuthorization, "{ echo auth_start >> \"\$test_dir/log\"; $startOk; }")
            .replace(restartAuthorization, "{ echo auth_restart >> \"\$test_dir/log\"; $restartOk; }")
            .replace(BinderReacceptPlan.shellAttachedCheck(authority), "binder_attached")
            .replace("/data/local/tmp", "\$test_dir")
            .replace("/proc/", "\$test_dir/proc/")
    }

    private fun fixture(): File = temporary.newFolder().apply {
        File(this, "proc/sys/kernel/random").mkdirs()
        File(this, "proc/uptime").writeText("1000.50 500.00\n")
        File(this, "proc/sys/kernel/random/boot_id").writeText("boot-1\n")
        File(this, "log").writeText("")
    }

    private fun setup(dir: File, realLock: Boolean): String = """
        test_dir=${SelfRestartPlan.shellQuote(dir.absolutePath)}
        id() { echo 2000; }
        pidof() { [ "§1" = shizuku_server ] && [ -f "§test_dir/live" ] && { cat "§test_dir/live"; return 0; }; return 1; }
        logcat() { return 1; }
        am() { echo "am §*" >> "§test_dir/log"; [ "§1" = start ] && touch "§test_dir/activity_started"; return 0; }
        settings() { echo "settings §*" >> "§test_dir/log"; [ "§1" = get ] && echo null; return 0; }
        binder_attached() { [ -f "§test_dir/reaccept_works" ] && [ -f "§test_dir/activity_started" ]; }
        server() {
          mkdir -p "§test_dir/proc/§1"
          printf '%s (%s) S 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 %s\n' "§1" "§2" "§3" > "§test_dir/proc/§1/stat"
        }
        fixture_start() {
          [ -f "§test_dir/start_dies" ] && return 0
          server 42 shizuku_server 172
          printf 'shizuku_server\000' > "§test_dir/proc/42/cmdline"
          echo 42 > "§test_dir/live"
          echo "§attempt 42" > "§test_dir/closepaw-shizuku-launch.status"
        }
    """.trimIndent().replace('§', '$') + "\n" + (if (realLock) "" else FAST_STUBS) + "\n"

    private companion object {
        /** Single-run fixtures: no real lock contention and no real waiting. */
        val FAST_STUBS = """
            flock() { return 0; }
            sleeps=0
            sleep() {
              sleeps=§((sleeps+1))
              if [ -f "§test_dir/unstable" ] && [ "§sleeps" = 2 ]; then server 42 shizuku_server 999; fi
            }
        """.trimIndent().replace('§', '$')
    }

    private fun start(dir: File, body: String, realLock: Boolean = false): Process =
        ProcessBuilder("sh", "-c", setup(dir, realLock) + body).redirectErrorStream(true).start()

    private fun run(dir: File, body: String): String {
        val process = start(dir, body)
        assertTrue(process.waitFor(60, TimeUnit.SECONDS))
        return process.inputStream.bufferedReader().use { it.readText() }
    }

    private fun status(dir: File): List<String> {
        val file = File(dir, "closepaw-atomic-recovery.status")
        return if (file.exists()) file.readLines().map { it.substringAfter(' ') } else emptyList()
    }

    private fun log(dir: File) = File(dir, "log").readLines()

    @Test fun generatedScriptsParse() {
        val scripts = listOf(
            atomicScript(AtomicRecoveryPlan.STABILITY_INTERVAL_S),
            AtomicRecoveryPlan.buildCommand(attemptId, "ai.closepaw", AccessibilityServiceSetting.AGENT, aliases,
                authority, startToken, restartToken),
            lockedRestartScript(),
            AtomicRecoveryPlan.buildLockedSelfRestartCommand(attemptId, "ai.closepaw", AccessibilityServiceSetting.AGENT,
                aliases, authority, restartToken),
            AtomicRecoveryPlan.STATUS_READ_COMMAND,
        )
        for (script in scripts) {
            val process = ProcessBuilder("sh", "-n", "-c", script).redirectErrorStream(true).start()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(process.inputStream.bufferedReader().use { it.readText() }, 0, process.exitValue())
        }
    }

    @Test fun dispatchIsDetachedAndRepliesAfterASecond() {
        val command = AtomicRecoveryPlan.buildCommand(attemptId, "ai.closepaw", AccessibilityServiceSetting.AGENT,
            aliases, authority, startToken, restartToken)
        assertTrue(command.startsWith("( nohup setsid sh -c '"))
        assertTrue(command.endsWith("${AtomicRecoveryPlan.PROCESS_NAME} </dev/null >/dev/null 2>&1 & ) ; " +
            "sleep 1; echo ${AtomicRecoveryPlan.DISPATCHED_MARKER}"))
    }

    @Test fun sharesTheHealCommandsStartGuardAndLock() {
        val heal = ShizukuHealPlan.buildHealCommand(authority, startToken)
        assertTrue(heal.contains(AtomicRecoveryPlan.START_RECORD))
        assertTrue(heal.contains("-lt ${AtomicRecoveryPlan.START_RECORD_GRACE_S} ]"))
        assertEquals(ShizukuHealPlan.START_LOCK_FILE, ShizukuServerForms.START_LOCK_FILE)
        val script = atomicScript()
        assertTrue(script.trimEnd().endsWith("} 8>>${ShizukuServerForms.START_LOCK_FILE}"))
        assertTrue(lockedRestartScript().trimEnd().endsWith("} 8>>${ShizukuServerForms.START_LOCK_FILE}"))
        // The one start form, with the server child's lock fds closed.
        assertEquals(1, script.split(ShizukuHealPlan.EXTRACTED_START_COMMAND).size - 1)
        assertTrue(ShizukuHealPlan.EXTRACTED_START_COMMAND.contains("8>&- 9>&-"))
        assertTrue(ShizukuHealPlan.EXTRACTED_START_COMMAND.contains(ShizukuServerForms.NICE_NAME_ARG))
    }

    @Test fun phasesAreOrderedInTheScript() {
        val script = atomicScript()
        val order = listOf(
            "flock -n 8", "phase ${AtomicRecoveryPlan.Phase.LOCKED}", ShizukuServerForms.SERVER_PIDS_FN,
            startAuthorization, ShizukuHealPlan.EXTRACTED_START_COMMAND, "phase ${AtomicRecoveryPlan.Phase.SAMPLE}",
            "phase ${AtomicRecoveryPlan.Phase.STABLE}", BinderReacceptPlan.launchCommand("ai.closepaw"),
            restartAuthorization, "phase ${AtomicRecoveryPlan.Phase.REGENERATING}", "am force-stop ai.closepaw",
        ).map { script.indexOf(it) }
        assertTrue(order.toString(), order.all { it >= 0 } && order == order.sorted())
        assertFalse(script.contains("sleep 2; am force-stop"))
    }

    @Test fun startStableReacceptThenRegenerateInOrder() {
        val dir = fixture()
        val output = run(dir, transform(atomicScript()))
        assertEquals(output, listOf("LOCKED", "STARTING", "SAMPLE 1 42:172", "SAMPLE 2 42:172", "SAMPLE 3 42:172",
            "STABLE 42:172", "REACCEPT_REQUESTED 42:172", "REACCEPT_TIMEOUT 42:172", "REGENERATING 42:172",
            "REGENERATED 42:172"), status(dir))
        val events = log(dir).map { it.split(' ').take(2).joinToString(" ") }
        assertEquals(listOf("auth_start", "start", "am start", "auth_restart", "am force-stop"), events.take(5))
        assertFalse(File(dir, "closepaw-shizuku-start.pending").exists())
        val text = File(dir, "closepaw-atomic-recovery.status").readText()
        assertEquals(AtomicRecoveryOutcome.Regenerated(ShizukuServerIdentity.Present(42, 172)),
            AtomicRecoveryPlan.parseStatus(text, attemptId))
    }

    @Test fun reacceptedBinderSkipsRegeneration() {
        val dir = fixture()
        File(dir, "reaccept_works").writeText("")
        run(dir, transform(atomicScript()))
        assertEquals("ACCEPTED 42:172", status(dir).last())
        assertFalse(log(dir).any { it == "auth_restart" || it.contains("force-stop") || it.startsWith("settings") })
        assertEquals(AtomicRecoveryOutcome.Accepted(ShizukuServerIdentity.Present(42, 172)),
            AtomicRecoveryPlan.parseStatus(File(dir, "closepaw-atomic-recovery.status").readText(), attemptId))
    }

    @Test fun existingNamedServerAbortsBeforeAnyWrite() {
        val dir = fixture()
        File(dir, "live").writeText("42\n")
        run(dir, transform(atomicScript()))
        assertEquals(listOf("LOCKED", "SERVER_PRESENT 42"), status(dir))
        assertEquals(emptyList<String>(), log(dir))
    }

    @Test fun existingUnnamedServerIsCountedByClassIdentity() {
        val dir = fixture()
        File(dir, "proc/77").mkdirs()
        File(dir, "proc/77/cmdline").writeBytes(
            "/system/bin/app_process\u0000-Djava.class.path=x\u0000/system/bin\u0000${ShizukuServerForms.ENTRY_CLASS}\u0000"
                .toByteArray(),
        )
        run(dir, transform(atomicScript()))
        assertEquals(listOf("LOCKED", "SERVER_PRESENT 77"), status(dir))
        assertEquals(emptyList<String>(), log(dir))
    }

    @Test fun deniedStartNeverRegenerates() {
        val dir = fixture()
        run(dir, transform(atomicScript(), startOk = false))
        assertEquals(listOf("LOCKED", "START_DENIED"), status(dir))
        assertEquals(listOf("auth_start"), log(dir))
        assertFalse(File(dir, "closepaw-shizuku-start.pending").exists())
    }

    @Test fun unstablePidNeverRegenerates() {
        val dir = fixture()
        File(dir, "unstable").writeText("")
        run(dir, transform(atomicScript()))
        assertEquals("UNSTABLE 42:172 42:999", status(dir).last())
        assertFalse(log(dir).any { it.startsWith("am") || it == "auth_restart" })
    }

    @Test fun deniedRecreationLeavesTheStableServerAlone() {
        val dir = fixture()
        run(dir, transform(atomicScript(), restartOk = false))
        assertEquals("RECREATION_DENIED 42:172", status(dir).last())
        assertFalse(log(dir).any { it.contains("force-stop") })
    }

    @Test fun deadServerKeepsTheStartGuard() {
        val dir = fixture()
        File(dir, "start_dies").writeText("")
        run(dir, transform(atomicScript()))
        assertEquals("DIED", status(dir).last())
        assertTrue(File(dir, "closepaw-shizuku-start.pending").exists())
    }

    @Test fun recentSharedStartRecordGuardsTheStart() {
        val dir = fixture()
        File(dir, "closepaw-shizuku-start.pending").writeText("boot-1 950\n")
        run(dir, transform(atomicScript()))
        assertEquals(listOf("LOCKED", "START_GUARDED"), status(dir))
        assertEquals(emptyList<String>(), log(dir))
    }

    @Test fun concurrentSequencesStartExactlyOnce() {
        assumeTrue(ProcessBuilder("sh", "-c", "command -v flock").start().waitFor() == 0)
        val dir = fixture()
        File(dir, "reaccept_works").writeText("")
        val body = transform(atomicScript())
        val processes = listOf(start(dir, body, realLock = true), start(dir, body, realLock = true))
        processes.forEach { assertTrue(it.waitFor(90, TimeUnit.SECONDS)) }
        assertEquals(listOf("start"), log(dir).filter { it == "start" })
        val all = listOf("closepaw-atomic-recovery.status.previous", "closepaw-atomic-recovery.status")
            .map { File(dir, it) }.filter { it.exists() }.joinToString("") { it.readText() }
        // The loser must be stopped by the flock (busy) or by the re-check under it — never by the
        // start record alone (which is what happens without the flock).
        assertTrue(all, all.contains("SERVER_PRESENT 42") || all.contains("LOCK_BUSY"))
    }

    @Test fun lockedSelfRestartRunsUnderTheStartLock() {
        val dir = fixture()
        liveServers(dir, 42 to 172L)
        run(dir, transform(lockedRestartScript()))
        assertEquals(listOf("LOCKED", "REGENERATING", "REGENERATED"), status(dir))
        assertEquals("auth_restart", log(dir).first())
        assertTrue(log(dir)[1].startsWith("am force-stop ai.closepaw"))
    }

    @Test fun lockedSelfRestartDeniedDoesNothing() {
        val dir = fixture()
        liveServers(dir, 42 to 172L)
        run(dir, transform(lockedRestartScript(), restartOk = false))
        assertEquals(listOf("LOCKED", "RECREATION_DENIED"), status(dir))
        assertEquals(listOf("auth_restart"), log(dir))
    }

    /** Review D2: no regeneration (and no authorization) unless exactly one server exists under the lock. */
    @Test fun lockedSelfRestartNeverRegeneratesWithoutExactlyOneServer() {
        val none = fixture()
        run(none, transform(lockedRestartScript()))
        assertEquals(listOf("LOCKED", "SERVER_ABSENT"), status(none))
        assertEquals(emptyList<String>(), log(none))
        assertEquals(AtomicRecoveryOutcome.ServerAbsent, AtomicRecoveryPlan.parseStatus(
            File(none, "closepaw-atomic-recovery.status").readText(), attemptId))

        val none2 = fixture()
        run(none2, transform(lockedRestartScript(ShizukuServerIdentity.Present(42, 172))))
        assertEquals(listOf("LOCKED", "SERVER_ABSENT"), status(none2))
        assertEquals(emptyList<String>(), log(none2))

        val two = fixture()
        liveServers(two, 42 to 172L, 43 to 5L)
        run(two, transform(lockedRestartScript()))
        assertEquals(listOf("LOCKED", "SERVER_MULTIPLE 42,43"), status(two))
        assertEquals(emptyList<String>(), log(two))
    }

    /** Review D2: on the live-server path the one server must still be the identity the pass saw. */
    @Test fun lockedSelfRestartRefusesAChangedServerIdentity() {
        val expected = ShizukuServerIdentity.Present(42, 172)
        for ((label, server) in listOf("restarted" to (42 to 999L), "replaced" to (77 to 172L))) {
            val dir = fixture()
            liveServers(dir, server)
            run(dir, transform(lockedRestartScript(expected)))
            val observed = "${server.first}:${server.second}"
            assertEquals(label, listOf("LOCKED", "IDENTITY_CHANGED 42:172 $observed"), status(dir))
            assertEquals(label, emptyList<String>(), log(dir))
            assertEquals(label,
                AtomicRecoveryOutcome.IdentityChanged(expected, ShizukuServerIdentity.Present(server.first, server.second)),
                AtomicRecoveryPlan.parseStatus(File(dir, "closepaw-atomic-recovery.status").readText(), attemptId))
        }
        val same = fixture()
        liveServers(same, 42 to 172L)
        run(same, transform(lockedRestartScript(expected)))
        assertEquals(listOf("LOCKED", "REGENERATING", "REGENERATED"), status(same))
        assertEquals("auth_restart", log(same).first())
    }

    @Test fun lockedSelfRestartChecksServersBeforeAuthorizing() {
        val script = lockedRestartScript(ShizukuServerIdentity.Present(42, 172))
        val order = listOf(
            "phase ${AtomicRecoveryPlan.Phase.LOCKED}", AtomicRecoveryPlan.PRE_STOP_SLEEP.trim(),
            "pids=\$(${ShizukuServerForms.SERVER_PIDS_FN})", "phase ${AtomicRecoveryPlan.Phase.SERVER_ABSENT}",
            "phase ${AtomicRecoveryPlan.Phase.SERVER_MULTIPLE}", "phase ${AtomicRecoveryPlan.Phase.IDENTITY_CHANGED}",
            restartAuthorization, "am force-stop ai.closepaw",
        ).map { script.indexOf(it) }
        assertTrue(order.toString(), order.all { it >= 0 } && order == order.sorted())
        assertFalse(lockedRestartScript().contains(AtomicRecoveryPlan.Phase.IDENTITY_CHANGED))
        val process = ProcessBuilder("sh", "-n", "-c", script).redirectErrorStream(true).start()
        assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
    }

    @Test fun lockedSelfRestartWaitsOutAHeldLock() {
        assumeTrue(ProcessBuilder("sh", "-c", "command -v flock").start().waitFor() == 0)
        val dir = fixture()
        val lock = File(dir, "closepaw-shizuku-start.lock").absolutePath
        val holder = ProcessBuilder("sh", "-c", "{ flock -n 8 && echo held; sleep 14; } 8>>${SelfRestartPlan.shellQuote(lock)}")
            .start()
        try {
            assertEquals("held", holder.inputStream.bufferedReader().readLine())
            val process = start(dir, transform(lockedRestartScript()), realLock = true)
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(listOf("LOCK_BUSY"), status(dir))
            assertEquals(emptyList<String>(), log(dir))
        } finally {
            holder.destroy()
        }
    }

    @Test fun regenerationBodyIsTheSelfRestartScriptWithoutItsPreStopSleep() {
        val full = SelfRestartPlan.restartScript("ai.closepaw", AccessibilityServiceSetting.AGENT, aliases)
        assertTrue(full.startsWith(AtomicRecoveryPlan.PRE_STOP_SLEEP))
        val body = AtomicRecoveryPlan.regenerationBody("ai.closepaw", AccessibilityServiceSetting.AGENT, aliases)
        assertEquals(full.removePrefix(AtomicRecoveryPlan.PRE_STOP_SLEEP), body)
        assertTrue(body.startsWith("am force-stop ai.closepaw;"))
    }

    @Test fun parserFiltersByAttemptAndMapsPhases() {
        val other = "fedcba9876543210"
        val text = """
            $other LOCKED
            $attemptId LOCKED
            $attemptId STARTING
            $attemptId SAMPLE 1 42:172
            $attemptId STABLE 42:172
            $other LOCK_BUSY
        """.trimIndent()
        val inProgress = AtomicRecoveryPlan.parseStatus(text, attemptId)
        assertEquals(AtomicRecoveryOutcome.InProgress("STABLE", ShizukuServerIdentity.Present(42, 172)), inProgress)
        assertFalse(inProgress.terminal)
        assertEquals(AtomicRecoveryOutcome.LockBusy, AtomicRecoveryPlan.parseStatus(text, other))
        assertEquals(AtomicRecoveryOutcome.NotFound, AtomicRecoveryPlan.parseStatus(text, "0000000000000000"))
        fun one(line: String) = AtomicRecoveryPlan.parseStatus("$attemptId STABLE 42:172\n$attemptId $line", attemptId)
        assertEquals(AtomicRecoveryOutcome.ServerPresent(listOf(42, 77)),
            AtomicRecoveryPlan.parseStatus("$attemptId SERVER_PRESENT 42,77", attemptId))
        assertEquals(AtomicRecoveryOutcome.Duplicate(listOf(42, 43)),
            AtomicRecoveryPlan.parseStatus("$attemptId DUPLICATE 42,43", attemptId))
        assertEquals(AtomicRecoveryOutcome.Died("/data/app/x", true),
            AtomicRecoveryPlan.parseStatus("$attemptId DIED terminal /data/app/x", attemptId))
        assertEquals(AtomicRecoveryOutcome.Died(null, false), AtomicRecoveryPlan.parseStatus("$attemptId DIED", attemptId))
        assertEquals(AtomicRecoveryOutcome.RecreationDenied(ShizukuServerIdentity.Present(42, 172)), one("RECREATION_DENIED 42:172"))
        assertEquals(AtomicRecoveryOutcome.Regenerating(ShizukuServerIdentity.Present(42, 172)), one("REGENERATING 42:172"))
        assertEquals(AtomicRecoveryOutcome.Malformed, AtomicRecoveryPlan.parseStatus("$attemptId ACCEPTED 42:172", attemptId))
        assertEquals(AtomicRecoveryOutcome.Malformed, AtomicRecoveryPlan.parseStatus("$attemptId NONSENSE", attemptId))
        assertNull(AtomicRecoveryPlan.stableIdentity("$attemptId STABLE junk", attemptId))
        assertEquals(AtomicRecoveryOutcome.ServerMultiple(listOf(42, 43)),
            AtomicRecoveryPlan.parseStatus("$attemptId SERVER_MULTIPLE 42,43", attemptId))
        assertEquals(AtomicRecoveryOutcome.IdentityChanged(ShizukuServerIdentity.Present(42, 172), null),
            AtomicRecoveryPlan.parseStatus("$attemptId IDENTITY_CHANGED 42:172 42:", attemptId))
        assertTrue(AtomicRecoveryOutcome.ServerAbsent.terminal)
    }

    @Test fun reconciliationOnTheNextProcess() {
        val id = ShizukuServerIdentity.Present(42, 172)
        assertEquals(AtomicRecoveryReconciliation.RECREATION_VERIFIED,
            AtomicRecoveryPlan.reconcile(AtomicRecoveryOutcome.Regenerating(id), processChanged = true))
        assertEquals(AtomicRecoveryReconciliation.RECREATION_UNRESOLVED,
            AtomicRecoveryPlan.reconcile(AtomicRecoveryOutcome.Regenerated(id), processChanged = false))
        assertEquals(AtomicRecoveryReconciliation.REACCEPTED,
            AtomicRecoveryPlan.reconcile(AtomicRecoveryOutcome.Accepted(id), processChanged = false))
        assertEquals(AtomicRecoveryReconciliation.SERVER_ONLY,
            AtomicRecoveryPlan.reconcile(AtomicRecoveryOutcome.InProgress("REACCEPT_TIMEOUT", id), processChanged = true))
        assertEquals(AtomicRecoveryReconciliation.NOTHING_STARTED,
            AtomicRecoveryPlan.reconcile(AtomicRecoveryOutcome.LockBusy, processChanged = true))
        assertEquals(AtomicRecoveryReconciliation.START_UNRESOLVED,
            AtomicRecoveryPlan.reconcile(AtomicRecoveryOutcome.Unstable("x"), processChanged = true))
        for (notExecuted in listOf(AtomicRecoveryOutcome.ServerAbsent, AtomicRecoveryOutcome.ServerMultiple(listOf(1, 2)),
            AtomicRecoveryOutcome.IdentityChanged(id, null))) {
            assertEquals(AtomicRecoveryReconciliation.NOTHING_STARTED,
                AtomicRecoveryPlan.reconcile(notExecuted, processChanged = true))
        }
    }

    @Test fun attemptIdsAreValidated() {
        assertTrue(AtomicRecoveryPlan.newAttemptId().matches(Regex("[0-9a-f]{16}")))
        val rejected = runCatching {
            AtomicRecoveryPlan.script("bad id", "ai.closepaw", AccessibilityServiceSetting.AGENT, aliases, authority,
                startToken, restartToken)
        }
        assertTrue(rejected.isFailure)
    }
}
