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

/**
 * Item 5: every start form and every count form agree on one server identity
 * ([ShizukuServerForms]): starts are named and serialized by the start flock, counts see a
 * server by name AND by class identity.
 */
class ServerFormsAlignmentTest {
    @get:Rule val temporary = TemporaryFolder()

    private val authority = "ai.closepaw.mcpcredential"
    private val token = "a".repeat(32)
    private val classPattern = ShizukuServerForms.ENTRY_CLASS.replace(".", "\\.")

    /** Every product count form, by name. */
    private fun countForms(): Map<String, String> = mapOf(
        "identity" to ShizukuHealPlan.IDENTITY_PROBE_COMMAND,
        "inventory" to ShizukuInventory.PROBE_COMMAND,
        "heal" to ShizukuHealPlan.buildHealCommand(authority, token),
        "watchdog" to HealWatchdogPlan.script(authority),
        "witness" to IdentityWitnessPlan.PROBE_COMMAND,
        "cgroup" to ServerCgroupPlan.PROBE_COMMAND,
        "death_harvest" to DeathWitnessPlan.buildHarvestCommand(0L),
        "atomic_recovery" to atomicRecovery(),
    )

    /** Item 2's sequence (Squad E) starts a server too: it must satisfy the same contract. */
    private fun atomicRecovery(): String = AtomicRecoveryPlan.script(
        "0123456789abcdef", "ai.closepaw", AccessibilityServiceSetting.AGENT, emptyList(), authority, token, "b".repeat(32),
    )

    /** Every product server-start builder. Add new start builders here (e.g. the atomic recovery sequence). */
    private fun startForms(): Map<String, String> = mapOf(
        "heal" to ShizukuHealPlan.buildHealCommand(authority, token),
        "atomic_recovery" to atomicRecovery(),
    )

    @Test fun everyCountFormEnumeratesByNameAndClassIdentity() {
        for ((name, form) in countForms()) {
            assertTrue(name, form.contains("${ShizukuServerForms.SERVER_PIDS_FN}()"))
            assertTrue(name, form.contains("§(${ShizukuServerForms.SERVER_PIDS_FN}".replace('§', '$')))
            assertTrue(name, form.contains("grep -qx '$classPattern'"))
            assertTrue(name, form.contains("pidof ${ShizukuServerForms.NICE_NAME}"))
            // Outside the shared function (and the pidof-failure guard) nothing counts by name only.
            val rest = form
                .replace(ShizukuServerForms.SERVER_PIDS_FUNCTION, "")
                .replace(HealWatchdogPlan.oneLine(ShizukuServerForms.SERVER_PIDS_FUNCTION), "")
                .replace("cp_enum_ok() { pidof ${ShizukuServerForms.NICE_NAME} >/dev/null 2>&1;", "")
            assertFalse(name, rest.contains("pidof ${ShizukuServerForms.NICE_NAME}"))
            assertFalse(name, rest.contains("by_name ${ShizukuServerForms.NICE_NAME}"))
        }
    }

    @Test fun everyStartFormIsNamedAndRunsUnderTheStartFlock() {
        assertEquals(ShizukuServerForms.START_LOCK_FILE, ShizukuHealPlan.START_LOCK_FILE)
        assertTrue(ShizukuHealPlan.ACQUIRE_START_LOCK.contains("flock -n 8 && { lk=1; break; }"))
        val start = ShizukuHealPlan.EXTRACTED_START_COMMAND
        assertTrue(start.contains("/system/bin/app_process"))
        assertTrue(start.contains(ShizukuServerForms.NICE_NAME_ARG))
        assertTrue(start.contains(ShizukuServerForms.ENTRY_CLASS))
        // app_process options precede the class; the nice name must be among them.
        assertTrue(start.indexOf(ShizukuServerForms.NICE_NAME_ARG) < start.indexOf(ShizukuServerForms.ENTRY_CLASS))
        // The detached server never inherits the start (8) or watchdog (9) lock.
        assertTrue(start.contains("8>&- 9>&-"))
        for ((name, form) in startForms()) {
            val begin = form.indexOf(ShizukuHealPlan.ACQUIRE_START_LOCK)
            val gate = form.indexOf("[ \"\$lk\" = 1 ] ||")
            val launch = form.indexOf(start)
            assertTrue(name, begin >= 0 && gate > begin && launch > gate)
            assertTrue(name, form.trimEnd().endsWith("} 8>>${ShizukuServerForms.START_LOCK_FILE}"))
        }
    }

    /** Guard: a server start literal can only live in the start builder that the test above covers. */
    @Test fun noOtherMainSourceBuildsAServerStart() {
        val root = File("src/main/kotlin")
        assumeTrue(root.isDirectory)
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.filter { file ->
            val text = file.readText()
            val startsServer = text.contains("/system/bin/app_process") &&
                (text.contains(ShizukuServerForms.ENTRY_CLASS) || text.contains("ShizukuServerForms.ENTRY_CLASS"))
            val reusesStart = text.contains("EXTRACTED_START_COMMAND") &&
                !(text.contains("START_LOCK_FILE") && text.contains("ACQUIRE_START_LOCK"))
            (startsServer && file.name !in setOf("MaintenancePolicy.kt", "ShizukuServerForms.kt")) ||
                (reusesStart && file.name != "MaintenancePolicy.kt")
        }.map { it.name }.toList()
        assertEquals(emptyList<String>(), offenders)
    }

    @Test fun watchdogV6ReplacesFormerCounters() {
        assertEquals("closepaw-heal-watchdog-v6", HealWatchdogPlan.NAME)
        assertEquals("closepaw-heal-watchdog-v3", HealWatchdogPlan.FORMER_NAME_ONLY_COUNTER)
        assertEquals("closepaw-heal-watchdog-v4", HealWatchdogPlan.FORMER_UNBOUNDED_COUNTER)
        assertEquals("closepaw-heal-watchdog-v5", HealWatchdogPlan.FORMER_FAST_LOOP_COUNTER)
        val launch = HealWatchdogPlan.launchCommand(HealWatchdogPlan.script(authority))
        assertTrue(launch.contains("|| matches ${HealWatchdogPlan.FORMER_NAME_ONLY_COUNTER} || matches ${HealWatchdogPlan.FORMER_UNBOUNDED_COUNTER} || matches ${HealWatchdogPlan.FORMER_FAST_LOOP_COUNTER}; then"))
        assertTrue(launch.contains("kill -TERM"))
        // The probe reports former versions as absent so ensure deploys v6.
        val probe = HealWatchdogPlan.probeCommand()
        assertTrue(probe.contains("if matches ${HealWatchdogPlan.NAME}; then"))
        assertFalse(probe.contains(HealWatchdogPlan.FORMER_NAME_ONLY_COUNTER))
        assertFalse(probe.contains(HealWatchdogPlan.FORMER_UNBOUNDED_COUNTER))
        assertFalse(probe.contains(HealWatchdogPlan.FORMER_FAST_LOOP_COUNTER))
        // Content-call contract unchanged.
        val script = HealWatchdogPlan.script(authority)
        assertTrue(script.contains("content call --uri content://$authority --method ${HealWatchdogPlan.METHOD}"))
        assertTrue(script.startsWith("{ flock -n 9 || exit 0; ${HealWatchdogPlan.oneLine(ShizukuServerForms.SERVER_PIDS_FUNCTION)}"))
        assertFalse(script.contains("\n"))
        // Absence and the witness line both use the shared enumeration.
        assertTrue(script.contains("if [ -n \"\$(${ShizukuServerForms.SERVER_PIDS_FN})\" ]; then absent_since=;"))
        assertTrue(script.contains("sp=\$(${ShizukuServerForms.SERVER_PIDS_FN} | head -n 1);"))
        // The identity witness still samples v3 through v5 during the hand-over.
        assertTrue(IdentityWitnessPlan.PROBE_COMMAND.contains("\"${HealWatchdogPlan.FORMER_NAME_ONLY_COUNTER}\""))
        assertTrue(IdentityWitnessPlan.PROBE_COMMAND.contains("\"${HealWatchdogPlan.FORMER_UNBOUNDED_COUNTER}\""))
        assertTrue(IdentityWitnessPlan.PROBE_COMMAND.contains("\"${HealWatchdogPlan.FORMER_FAST_LOOP_COUNTER}\""))
    }

    @Test fun oneLineKeepsCompoundOpenersAndTerminatesCommands() {
        assertEquals("f() { { a | b; for x in y; do c; done; } | d; };",
            HealWatchdogPlan.oneLine("f() {\n  {\n    a | b\n    for x in y; do\n      c\n    done\n  } | d\n}"))
        assertEquals("if a; then b; else c; fi;", HealWatchdogPlan.oneLine("if a; then\nb\nelse\nc\nfi"))
    }

    @Test fun inventoryCountsUnnamedServersWithoutChangingIdentityEquality() {
        val one = ShizukuInventory.parseWithEvidence("2100 5000 ${ShizukuInventory.UNNAMED_TAG}\n")
        assertEquals(ShizukuInventory.One(ShizukuServerIdentity.Present(2100, 5000)), one.inventory)
        assertEquals(listOf(2100), one.unnamedPids)
        assertEquals("unnamed=2100", one.unnamedText)
        assertEquals(ShizukuInventory.parse("2100 5000"), ShizukuInventory.parse("2100 5000 u"))
        val both = ShizukuInventory.parseWithEvidence("2100 5000 u\n29778 6000")
        assertEquals(ShizukuInventory.Multiple(listOf(
            ShizukuServerIdentity.Present(2100, 5000), ShizukuServerIdentity.Present(29778, 6000),
        )), both.inventory)
        assertEquals(listOf(2100), both.unnamedPids)
        assertEquals("", ShizukuInventory.parseWithEvidence("29778 6000").unnamedText)
        for (invalid in listOf("2100 5000 x", "2100 5000 u u", "u", "2100 u", "UNKNOWN", "2100 5000 u\n2100 5000")) {
            assertEquals(invalid, ShizukuInventory.Unavailable, ShizukuInventory.parse(invalid))
        }
        assertEquals(ShizukuInventory.Absent, ShizukuInventory.parse("ABSENT\n"))
        // A start's own read-back still parses only the named two-field form.
        assertEquals(ShizukuStartOutcome.Unparsed, ShizukuHealPlan.parseStartOutcome("HEAL_STARTED 2100 5000 u\n"))
    }

    @Test fun healAbortsOnAnyUnnamedOrMultipleSurvivor() {
        val heal = ShizukuHealPlan.buildHealCommand(authority, token)
        assertTrue(heal.contains("*\"\$nl\"*|*' ${ShizukuInventory.UNNAMED_TAG}'|UNKNOWN) printf"))
        assertTrue(heal.contains("nl=\$(printf '\\nx'); nl=\${nl%x}"))
    }

    // ---- shell fixtures: fake /proc, never the real one ------------------------------------------

    private fun shellAvailable(): Boolean = ProcessBuilder(
        "sh", "-c", "command -v tr && command -v grep && command -v sort && command -v sed && command -v awk",
    ).start().waitFor() == 0

    private fun stat(pid: Int, comm: String, ticks: Long, state: String = "S") =
        "$pid ($comm) $state ${"0 ".repeat(18)}$ticks\n"

    private fun process(proc: File, pid: Int, argv: List<String>, comm: String, ticks: Long, cgroup: String) {
        val dir = File(proc, pid.toString()).apply { mkdirs() }
        File(dir, "cmdline").writeBytes(argv.joinToString("") { "$it\u0000" }.toByteArray())
        File(dir, "stat").writeText(stat(pid, comm, ticks))
        File(dir, "cgroup").writeText("0::$cgroup\n")
    }

    private val adbdGroup = "/system/uid_0/pid_25359"
    private val unnamedArgv = listOf(
        "/system/bin/app_process", "-Djava.class.path=/data/app/x/base.apk", "-Dshizuku.library.path=/x",
        "/system/bin", ShizukuServerForms.ENTRY_CLASS,
    )
    // The start supervisor: argv[0] is sh and one script line is exactly the class name.
    private val supervisorArgv = listOf(
        "sh", "-c", "{\n  CLASSPATH=x /system/bin/app_process /system/bin ${ShizukuServerForms.NICE_NAME_ARG} \\\n" +
            "${ShizukuServerForms.ENTRY_CLASS}\n}", "closepaw-shizuku-launch", "/data/app/x", "/x", "1:2",
    )

    /** unnamed 101, supervisor 102, unrelated app_process 103, optional named 104, adbd 25359. */
    private fun fixture(withNamed: Boolean): File {
        val root = temporary.newFolder()
        val proc = File(root, "proc").apply { mkdirs() }
        process(proc, 101, unnamedArgv, "app_process", 5000, adbdGroup)
        process(proc, 102, supervisorArgv, "sh", 4000, adbdGroup)
        process(proc, 103, listOf("app_process", "/system/bin", "com.other.Main"), "app_process", 3000, adbdGroup)
        if (withNamed) process(proc, 104, listOf(ShizukuServerForms.NICE_NAME), "shizuku_server", 6000, adbdGroup)
        process(proc, 25359, listOf("/apex/com.android.adbd/bin/adbd"), "adbd", 2000, adbdGroup)
        File(proc, "self").mkdirs()
        File(proc, "self/cmdline").writeBytes("sh\u0000".toByteArray())
        File(proc, "uptime").writeText("12345.67 100.00\n")
        return root
    }

    private fun runFixture(script: String, root: File): String {
        // pidof is emulated from the fake /proc: a name matches argv[0] exactly (named server).
        val setup = """
            FX=${SelfRestartPlan.shellQuote(root.absolutePath)}
            id() { echo 2000; }
            pidof() {
              case "§1" in adbd) echo 25359; return 0;; esac
              r=; for f in "§FX"/proc/[0-9]*/cmdline; do
                a=§(head -c 8192 "§f" 2>/dev/null | tr '\000' '\n' | head -n 1); [ "§a" = "§1" ] && { q=§{f%/cmdline}; r="§r §{q##*/}"; }
              done
              [ -n "§r" ] || return 1; echo §r
            }
        """.trimIndent().replace('§', '$')
        val body = script.replace("/proc/", "\$FX/proc/").replace("/data/local/tmp", "\$FX")
        val process = ProcessBuilder("sh", "-c", "$setup\n$body").redirectErrorStream(false).start()
        assertTrue(process.waitFor(15, TimeUnit.SECONDS))
        return process.inputStream.bufferedReader().use { it.readText() }.trim()
    }

    @Test fun fixtureCountsTheUnnamedServerAndIgnoresTheSupervisor() {
        assumeTrue(shellAvailable())
        val lone = fixture(withNamed = false)
        assertEquals("101", runFixture(ShizukuHealPlan.COUNT_PRELUDE + "\ncp_server_pids", lone))
        assertEquals("101", runFixture(HealWatchdogPlan.oneLine(ShizukuServerForms.SERVER_PIDS_FUNCTION) + "\ncp_server_pids", lone))
        val inventory = runFixture(ShizukuInventory.PROBE_COMMAND, lone)
        assertEquals("101 5000 ${ShizukuInventory.UNNAMED_TAG}", inventory)
        assertEquals(ShizukuInventory.One(ShizukuServerIdentity.Present(101, 5000)), ShizukuInventory.parse(inventory))
        assertEquals("101 5000", runFixture(ShizukuHealPlan.IDENTITY_PROBE_COMMAND, lone))
        val witness = IdentityWitnessPlan.parseProbe(runFixture(IdentityWitnessPlan.PROBE_COMMAND, lone))
        assertEquals(WitnessObs.Seen(WitnessProcess(101, 5000, "S", "0::$adbdGroup")), witness?.server)

        val pair = fixture(withNamed = true)
        assertEquals("101\n104", runFixture(ShizukuHealPlan.COUNT_PRELUDE + "\ncp_server_pids", pair))
        val evidence = ShizukuInventory.parseWithEvidence(runFixture(ShizukuInventory.PROBE_COMMAND, pair))
        assertEquals(ShizukuInventory.Multiple(listOf(
            ShizukuServerIdentity.Present(101, 5000), ShizukuServerIdentity.Present(104, 6000),
        )), evidence.inventory)
        assertEquals(listOf(101), evidence.unnamedPids)
        assertEquals("UNKNOWN", runFixture(ShizukuHealPlan.IDENTITY_PROBE_COMMAND, pair))
    }

    @Test fun fixtureWatchdogWitnessesTheUnnamedServerAndDoesNotReportAbsence() {
        assumeTrue(shellAvailable())
        val root = fixture(withNamed = false)
        val oneLoop = HealWatchdogPlan.script(authority)
            .replace("-ge ${HealWatchdogPlan.WITNESS_EVERY_LOOPS} ]; then w=0; witness", "-ge 1 ]; then w=0; witness")
            .replace("sleep ${HealWatchdogPlan.LOOP_S};", "break;")
        runFixture("flock() { return 0; }\n$oneLoop", root)
        val log = File(root, "closepaw-heal-watchdog.log").readLines()
        val witness = log.single { it.startsWith("W ") }.split(' ')
        assertEquals("101:5000", witness[3])
        assertFalse(log.any { it.contains("(absent)") })
    }
}
