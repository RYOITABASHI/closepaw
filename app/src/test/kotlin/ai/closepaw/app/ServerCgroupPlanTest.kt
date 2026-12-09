package ai.closepaw.app

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Item 6: read-only cgroup probe, verdict, and the opt-in, re-read-verified migration. */
class ServerCgroupPlanTest {
    @get:Rule val temporary = TemporaryFolder()

    private val adbd = "/system/uid_0/pid_25359"
    private val dedicated = "/system/uid_2000/${ServerCgroupPlan.DEDICATED_LEAF}"

    /** The 2026-12-08 shape: server 29778 in adbd's group, nothing writable by shell uid 2000. */
    private fun probe(
        system: String = "procs=- dir=-",
        root: String = "procs=- dir=-",
        uidDir: String = "procs=- dir=- exists=-",
        server: String = "SRV 29778 5000 $adbd",
        adbdLine: String = "ADBD 25359 2000 $adbd",
        mount: String = "/sys/fs/cgroup",
    ) = """
        CGPROBE v1 uid=2000
        CG2 $mount
        SELF $adbd
        $adbdLine
        $server
        P $adbd procs=- dir=- exists=d
        P /system/uid_0 procs=- dir=- exists=d
        P /system $system exists=d
        P /system/uid_2000 $uidDir
        P $dedicated procs=- dir=- exists=-
        P / $root exists=d
        CGEND
    """.trimIndent()

    private fun assess(output: String) = ServerCgroupPlan.assess(ServerCgroupPlan.parseProbe(output))

    @Test fun parsesThe1208Shape() {
        val parsed = ServerCgroupPlan.parseProbe(probe())!!
        assertEquals(2000, parsed.uid)
        assertEquals("/sys/fs/cgroup", parsed.cgroup2Mount)
        assertEquals(adbd, parsed.self)
        assertEquals(listOf(CgroupProcess(25359, 2000, adbd)), parsed.adbd)
        assertEquals(listOf(CgroupProcess(29778, 5000, adbd)), parsed.servers)
        assertEquals(CgroupPathAccess(procsWritable = false, dirWritable = false, exists = true), parsed.paths["/system"])
        assertEquals(CgroupPathAccess(false, false, false), parsed.paths[dedicated])
        assertEquals(6, parsed.paths.size)
    }

    @Test fun the1208ShapeIsBlockedByTheCommonAncestorAndParentRules() {
        val a = assess(probe())
        assertEquals(ServerCgroupVerdict.BLOCKED, a.verdict)
        assertEquals(adbd, a.adbdCgroup)
        assertEquals(29778, a.server?.pid)
        assertEquals(listOf(
            "parent_dir_not_writable:/system",
            "ancestor_procs_not_writable:/system",
            "dst_procs_not_writable:/",
            "ancestor_procs_not_writable:/",
        ), a.blockers)
        assertNull(ServerCgroupPlan.migrationFragment(a))
        assertNull(ServerCgroupPlan.buildMigrationCommand(a))
        assertTrue(a.summary().startsWith("verdict=blocked srv=29778:5000 srv_cg=$adbd adbd_cg=$adbd blockers="))
    }

    @Test fun writableCommonAncestorAndParentMakeTheDedicatedLeafMigratable() {
        val a = assess(probe(system = "procs=w dir=w"))
        assertEquals(ServerCgroupVerdict.MIGRATABLE, a.verdict)
        assertEquals(dedicated, a.target)
        assertEquals(listOf("/system/uid_2000", dedicated), a.create)
        // A writable destination alone is not enough: the common ancestor's procs must be writable too.
        val onlyParent = assess(probe(system = "procs=- dir=w"))
        assertEquals(ServerCgroupVerdict.BLOCKED, onlyParent.verdict)
        assertTrue(onlyParent.blockers.contains("ancestor_procs_not_writable:/system"))
    }

    @Test fun rootIsTheFallbackTarget() {
        val a = assess(probe(root = "procs=w dir=-"))
        assertEquals(ServerCgroupVerdict.MIGRATABLE, a.verdict)
        assertEquals("/", a.target)
        assertEquals(emptyList<String>(), a.create)
    }

    @Test fun existingUidDirectoryOnlyNeedsTheLeaf() {
        val a = assess(probe(system = "procs=w dir=-", uidDir = "procs=- dir=w exists=d"))
        assertEquals(ServerCgroupVerdict.MIGRATABLE, a.verdict)
        assertEquals(listOf(dedicated), a.create)
    }

    @Test fun nonSystemLayoutUsesTheRootAsCommonAncestor() {
        val group = "/uid_0/pid_812"
        val out = """
            CGPROBE v1 uid=2000
            CG2 /sys/fs/cgroup
            ADBD 812 100 $group
            SRV 900 200 $group
            P $group procs=- dir=- exists=d
            P /uid_0 procs=- dir=- exists=d
            P /uid_2000 procs=- dir=- exists=-
            P /uid_2000/${ServerCgroupPlan.DEDICATED_LEAF} procs=- dir=- exists=-
            P / procs=- dir=- exists=d
            CGEND
        """.trimIndent()
        val a = assess(out)
        assertEquals(ServerCgroupVerdict.BLOCKED, a.verdict)
        assertEquals(listOf(
            "parent_dir_not_writable:/", "ancestor_procs_not_writable:/", "dst_procs_not_writable:/",
        ), a.blockers)
    }

    @Test fun otherVerdicts() {
        assertEquals(ServerCgroupVerdict.UNOBSERVED, assess("").verdict)
        assertEquals(ServerCgroupVerdict.UNOBSERVED, assess(probe().replace("CGEND", "")).verdict)
        assertEquals(ServerCgroupVerdict.NO_CGROUP2, assess(probe().replace("CG2 /sys/fs/cgroup", "CG2 ")).verdict)
        assertEquals(ServerCgroupVerdict.NO_SERVER, assess(probe(server = "")).verdict)
        assertEquals(ServerCgroupVerdict.MULTIPLE_SERVERS,
            assess(probe(server = "SRV 29778 5000 $adbd\nSRV 2100 4000 $adbd")).verdict)
        assertEquals(ServerCgroupVerdict.ADBD_UNOBSERVED, assess(probe(adbdLine = "")).verdict)
        assertEquals(ServerCgroupVerdict.UNOBSERVED, assess(probe(server = "SRV 29778 5000 ")).verdict)
        assertEquals(ServerCgroupVerdict.UNOBSERVED, assess(probe(server = "SRV 29778  $adbd")).verdict)
        val separate = assess(probe(server = "SRV 29778 5000 /system/uid_2000/${ServerCgroupPlan.DEDICATED_LEAF}"))
        assertEquals(ServerCgroupVerdict.SEPARATE, separate.verdict)
        assertNull(ServerCgroupPlan.migrationFragment(separate))
    }

    @Test fun pathHelpers() {
        assertEquals("/system", ServerCgroupPlan.commonAncestor(adbd, dedicated))
        assertEquals("/", ServerCgroupPlan.commonAncestor(adbd, "/"))
        assertEquals("/", ServerCgroupPlan.commonAncestor("/uid_0/pid_1", "/uid_2000/x"))
        assertEquals("/system/uid_0", ServerCgroupPlan.parent(adbd))
        assertEquals("/", ServerCgroupPlan.parent("/system"))
        assertEquals(listOf(dedicated, "/"), ServerCgroupPlan.candidates(adbd, 2000))
        assertEquals(listOf("/"), ServerCgroupPlan.candidates("/", 2000))
        assertEquals(listOf("/"), ServerCgroupPlan.candidates(adbd, null))
    }

    @Test fun probeIsReadOnly() {
        val p = ServerCgroupPlan.PROBE_COMMAND
        assertFalse(p.contains("mkdir"))
        assertFalse(Regex(">\\s*\"?[^ ;]*cgroup\\.procs").containsMatchIn(p))
        // The only redirections are to /dev/null.
        assertFalse(p.replace("2>/dev/null", "").replace(">/dev/null", "").replace("2>&1", "").contains(">"))
        assertTrue(p.contains("[ -w \"\$d/cgroup.procs\" ]"))
        assertTrue(p.contains("${ShizukuServerForms.SERVER_PIDS_FN}()"))
        assertTrue(p.contains("pidof adbd"))
        assertTrue(p.contains("'\$3 == \"cgroup2\""))
    }

    @Test fun migrationIsOptInIdentityCheckedAndVerifiedByReRead() {
        val a = assess(probe(system = "procs=w dir=w"))
        val fragment = ServerCgroupPlan.migrationFragment(a)!!
        assertTrue(fragment.contains("cgm_p=29778; cgm_k=5000; cgm_src='$adbd'; cgm_dst='$dedicated'"))
        val identity = fragment.indexOf("[ \"\$(cgm_ticks)\" = \"\$cgm_k\" ]")
        val write = fragment.indexOf("echo \"\$cgm_p\" > ")
        val reread = fragment.indexOf("cgm_now=\$(cgm_cg)")
        assertTrue(identity in 0 until write)
        assertTrue(write in 0 until reread)
        assertEquals(1, Regex("> \"\\\$cgm_root").findAll(fragment).count())
        assertTrue(fragment.contains("if [ \"\$cgm_now\" = \"\$cgm_dst\" ] && [ \"\$cgm_nk\" = \"\$cgm_k\" ]"))
        assertFalse(fragment.contains("exit"))
        val command = ServerCgroupPlan.buildMigrationCommand(a)!!
        assertTrue(command.contains(ShizukuHealPlan.ACQUIRE_START_LOCK))
        assertTrue(command.endsWith("} 8>>${ShizukuServerForms.START_LOCK_FILE}"))
        // Unsafe paths never reach the shell.
        assertNull(ServerCgroupPlan.migrationFragment(a.copy(target = "/system/../x")))
        assertNull(ServerCgroupPlan.migrationFragment(a.copy(target = "/a b")))
    }

    @Test fun migrationOutcomes() {
        assertEquals(CgroupMigrationOutcome.Verified(dedicated), ServerCgroupPlan.parseMigration("CGMIGRATE_OK $dedicated\n"))
        assertEquals(CgroupMigrationOutcome.Failed("rc=1 now=$adbd"), ServerCgroupPlan.parseMigration("CGMIGRATE_FAILED rc=1 now=$adbd"))
        assertEquals(CgroupMigrationOutcome.Aborted("identity"), ServerCgroupPlan.parseMigration("CGMIGRATE_ABORT identity"))
        assertEquals(CgroupMigrationOutcome.Unparsed, ServerCgroupPlan.parseMigration(""))
        assertEquals(CgroupMigrationOutcome.Unparsed, ServerCgroupPlan.parseMigration("CGMIGRATE_OK not a path"))
    }

    // ---- shell fixtures: a fake cgroup tree and fake /proc; never the real ones --------------------

    private fun fixtureUsable(): Boolean {
        val tools = ProcessBuilder("sh", "-c", "command -v awk && command -v sed && command -v tr && command -v grep")
            .start().waitFor() == 0
        // `[ -w ]` is always true for root, so a read-only fixture can only be modelled as non-root.
        val uid = ProcessBuilder("id", "-u").start().inputStream.bufferedReader().use { it.readText().trim() }
        return tools && uid != "0"
    }

    private val restricted = mutableListOf<File>()

    /** Restores write permission so the temporary folder can be deleted. */
    @After fun restoreWritable() {
        restricted.forEach { it.setWritable(true, true) }
    }

    private fun tree(writable: Set<String>): File {
        val root = temporary.newFolder()
        val proc = File(root, "proc").apply { mkdirs() }
        fun process(pid: Int, argv: List<String>, ticks: Long) {
            val d = File(proc, "$pid").apply { mkdirs() }
            d.resolve("cmdline").writeBytes(argv.joinToString("") { "$it\u0000" }.toByteArray())
            d.resolve("stat").writeText("$pid (x) S ${"0 ".repeat(18)}$ticks\n")
            d.resolve("cgroup").writeText("0::$adbd\n")
        }
        process(101, listOf("/system/bin/app_process", "/system/bin", ShizukuServerForms.ENTRY_CLASS), 5000)
        process(25359, listOf("/apex/com.android.adbd/bin/adbd"), 2000)
        File(proc, "self").mkdirs()
        File(proc, "self/cgroup").writeText("0::$adbd\n")
        val cg = File(root, "cg")
        File(proc, "mounts").writeText("none ${cg.absolutePath} cgroup2 rw 0 0\n")
        for (path in listOf("", "/system", "/system/uid_0", adbd)) {
            val dir = File(cg, path).apply { mkdirs() }
            File(dir, "cgroup.procs").writeText("")
        }
        for (path in listOf("", "/system", "/system/uid_0", adbd)) {
            val dir = File(cg, path)
            val w = path.ifEmpty { "/" } in writable
            restricted += dir
            restricted += File(dir, "cgroup.procs")
            File(dir, "cgroup.procs").setWritable(w, false)
            dir.setWritable(w, false)
        }
        return root
    }

    private fun run(script: String, root: File, extra: String = ""): String {
        val setup = """
            FX=${SelfRestartPlan.shellQuote(root.absolutePath)}
            id() { echo 2000; }
            pidof() { case "§1" in adbd) echo 25359; return 0;; *) return 1;; esac; }
        """.trimIndent().replace('§', '$') + "\n" + extra
        val body = script.replace("/proc/", "\$FX/proc/")
        val process = ProcessBuilder("sh", "-c", "$setup\n$body").start()
        assertTrue(process.waitFor(15, TimeUnit.SECONDS))
        return process.inputStream.bufferedReader().use { it.readText() }.trim()
    }

    @Test fun fixtureProbeMeasuresTheBlockedShape() {
        assumeTrue(fixtureUsable())
        val root = tree(writable = emptySet())
        val out = run(ServerCgroupPlan.PROBE_COMMAND, root)
        assertTrue(out, out.contains("SRV 101 5000 $adbd"))
        assertTrue(out, out.contains("ADBD 25359 2000 $adbd"))
        assertTrue(out, out.contains("P /system procs=- dir=- exists=d"))
        assertTrue(out, out.contains("P $dedicated procs=- dir=- exists=-"))
        val parsed = ServerCgroupPlan.parseProbe(out)!!
        assertEquals(File(root, "cg").absolutePath, parsed.cgroup2Mount)
        assertEquals(ServerCgroupVerdict.BLOCKED, ServerCgroupPlan.assess(parsed).verdict)
    }

    @Test fun fixtureMigrationIsVerifiedOnlyByReReadingProcCgroup() {
        assumeTrue(fixtureUsable())
        val root = tree(writable = setOf("/system"))
        val probeOut = run(ServerCgroupPlan.PROBE_COMMAND, root)
        val a = ServerCgroupPlan.assess(ServerCgroupPlan.parseProbe(probeOut))
        assertEquals(probeOut, ServerCgroupVerdict.MIGRATABLE, a.verdict)
        val real = a
        // Stands in for the kernel creating cgroup files on mkdir. A fixture write cannot move a
        // process, so the re-read still shows adbd's group: the outcome must be FAILED, not OK.
        val kernelMkdir = "mkdir() { command mkdir \"\$@\" && : > \"\$1/cgroup.procs\"; }"
        val out = run(ServerCgroupPlan.migrationFragment(real)!!, root, kernelMkdir)
        assertEquals(CgroupMigrationOutcome.Failed("rc=0 now=$adbd"), ServerCgroupPlan.parseMigration(out))
        assertEquals("101\n", File(root, "cg$dedicated/cgroup.procs").readText())
        // A recycled pid aborts before anything is created or written.
        val again = tree(writable = setOf("/system"))
        val stale = real.copy(server = real.server!!.copy(startTicks = 4999), cgroup2Mount = File(again, "cg").absolutePath)
        assertEquals(CgroupMigrationOutcome.Aborted("identity"),
            ServerCgroupPlan.parseMigration(run(ServerCgroupPlan.migrationFragment(stale)!!, again, kernelMkdir)))
        assertFalse(File(again, "cg/system/uid_2000").exists())
    }
}
