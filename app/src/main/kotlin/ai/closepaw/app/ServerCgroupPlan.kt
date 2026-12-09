package ai.closepaw.app

/**
 * Item 6 (recurrence-prevention bundle, 2026-12-09): can the Shizuku server live outside adbd's
 * cgroup, from the positions ClosePaw can act from?
 *
 * Mechanism (2026-12-08 co-deaths): init places each service in its own cgroup v2 process group
 * (`<cg2>[/system]/uid_<uid>/pid_<pid>`, 12-08 shape `/system/uid_0/pid_25359`) and, when the
 * service exits or restarts, kills every process still in that group (KillProcessGroup). A server
 * started from an adb shell (ClosePaw's own ADB channel, or a Shizuku `newProcess` child of an
 * earlier server) inherits adbd's group: `setsid`/`nohup` change the session, never the cgroup.
 *
 * cgroup v2 migration rule: the writer of `<dst>/cgroup.procs` needs write access to that file
 * AND to the `cgroup.procs` of the common ancestor of source and destination (creating a fresh
 * child needs write access to the parent directory). Every candidate outside adbd's group has a
 * common ancestor at `[/system]` or the root, whose files libprocessgroup creates system-owned,
 * and SELinux must allow the writer's domain too. Whether shell uid 2000 can write any of them is
 * not knowable offline, so this plan MEASURES it read-only ([PROBE_COMMAND]: `[ -w ]` tests only,
 * which go through access(2), i.e. DAC and SELinux) and the verdict says which rule blocks.
 *
 * Migration ([migrationFragment] / [buildMigrationCommand]) exists only for a probe that found a
 * fully writable route ([ServerCgroupVerdict.MIGRATABLE]), re-checks the server identity first,
 * and is verified only by re-reading `/proc/<pid>/cgroup`. Nothing here stops adbd or starts a
 * server.
 */
internal enum class ServerCgroupVerdict {
    /** Probe output missing or malformed. */
    UNOBSERVED,
    /** No cgroup2 mount found: the process-group mechanism this plan reasons about is absent. */
    NO_CGROUP2,
    NO_SERVER,
    /** More than one server: never migrate an ambiguous identity. */
    MULTIPLE_SERVERS,
    ADBD_UNOBSERVED,
    /** The server already lives outside every observed adbd cgroup. */
    SEPARATE,
    /** Shares adbd's cgroup and a route out is writable by the probing uid. */
    MIGRATABLE,
    /** Shares adbd's cgroup and no route out is writable; [ServerCgroupAssessment.blockers] says why. */
    BLOCKED,
}

/** One probed cgroup path (relative to the cgroup2 mount); flags are `[ -w ]` / `[ -d ]` results. */
internal data class CgroupPathAccess(
    val procsWritable: Boolean,
    val dirWritable: Boolean,
    val exists: Boolean,
)

internal data class CgroupProcess(val pid: Int, val startTicks: Long?, val cgroup: String)

internal data class ServerCgroupProbe(
    val uid: Int?,
    val cgroup2Mount: String?,
    val self: String?,
    val adbd: List<CgroupProcess>,
    val servers: List<CgroupProcess>,
    val paths: Map<String, CgroupPathAccess>,
)

internal data class ServerCgroupAssessment(
    val verdict: ServerCgroupVerdict,
    val server: CgroupProcess? = null,
    val adbdCgroup: String? = null,
    /** Destination cgroup (relative path) when [verdict] is MIGRATABLE. */
    val target: String? = null,
    /** Directories to create, parent first, before [target] can receive the pid. */
    val create: List<String> = emptyList(),
    /** Measured reasons per candidate, e.g. `ancestor_procs_not_writable:/system`. */
    val blockers: List<String> = emptyList(),
    val cgroup2Mount: String? = null,
) {
    /** One journal/heartbeat line; bounded. */
    fun summary(): String = buildString {
        append("verdict=").append(verdict.name.lowercase())
        server?.let { append(" srv=").append(it.pid).append(':').append(it.startTicks ?: "").append(" srv_cg=").append(it.cgroup) }
        adbdCgroup?.let { append(" adbd_cg=").append(it) }
        target?.let { append(" target=").append(it) }
        if (blockers.isNotEmpty()) append(" blockers=").append(blockers.joinToString(","))
    }.take(1024)
}

internal sealed interface CgroupMigrationOutcome {
    data class Verified(val cgroup: String) : CgroupMigrationOutcome
    data class Failed(val detail: String) : CgroupMigrationOutcome
    data class Aborted(val reason: String) : CgroupMigrationOutcome
    data object Unparsed : CgroupMigrationOutcome
}

internal object ServerCgroupPlan {
    const val PROBE_MARKER = "CGPROBE"
    const val END_MARKER = "CGEND"
    /** The leaf a migrated server would get, under `[prefix]/uid_<uid>/`; never a service's pid_ group. */
    const val DEDICATED_LEAF = "closepaw_shizuku_server"
    const val MIGRATE_OK = "CGMIGRATE_OK"
    const val MIGRATE_FAILED = "CGMIGRATE_FAILED"
    const val MIGRATE_ABORT = "CGMIGRATE_ABORT"

    /**
     * Read-only. Prints the probing uid, the cgroup2 mount, its own / adbd's / each server's v2
     * cgroup, and for every ancestor of the server's cgroup plus the candidate targets
     * (`<prefix>/uid_<uid>`, `<prefix>/uid_<uid>/[DEDICATED_LEAF]`, root) whether `cgroup.procs`
     * and the directory are writable by the probing uid. Writes nothing.
     */
    val PROBE_COMMAND: String = ShizukuHealPlan.COUNT_PRELUDE + "\n" + """
        u=§(id -u 2>/dev/null)
        echo "$PROBE_MARKER v1 uid=§u"
        cg2=§(awk '§3 == "cgroup2" { print §2; exit }' /proc/mounts 2>/dev/null)
        echo "CG2 §cg2"
        cgp_cg() { sed -n 's/^0:://p' "/proc/§1/cgroup" 2>/dev/null | head -n 1; }
        cgp_ticks() { sed -n 's/^.*) //p' "/proc/§1/stat" 2>/dev/null | awk '{print §20}'; }
        cgp_w() {
          [ -n "§cg2" ] || return 0
          case "§1" in /) d="§cg2";; *) d="§cg2§1";; esac
          pw=-; dw=-; ex=-
          [ -d "§d" ] && ex=d
          [ -w "§d/cgroup.procs" ] && pw=w
          [ -w "§d" ] && dw=w
          echo "P §1 procs=§pw dir=§dw exists=§ex"
        }
        echo "SELF §(cgp_cg self)"
        for p in §(pidof adbd 2>/dev/null); do
          case "§p" in ''|*[!0-9]*) continue;; esac
          echo "ADBD §p §(cgp_ticks §p) §(cgp_cg §p)"
        done
        for p in §(${ShizukuServerForms.SERVER_PIDS_FN}); do
          s=§(cgp_cg §p)
          echo "SRV §p §(cgp_ticks §p) §s"
          case "§s" in /*) ;; *) continue;; esac
          a=§s
          while [ -n "§a" ] && [ "§a" != / ]; do cgp_w "§a"; a=§{a%/*}; done
          case "§s" in */uid_*/pid_*) pfx=§{s%/uid_*};; *) pfx=;; esac
          cgp_w "§pfx/uid_§u"
          cgp_w "§pfx/uid_§u/$DEDICATED_LEAF"
        done
        cgp_w /
        echo $END_MARKER
    """.trimIndent().replace('§', '$')

    private val PATH = Regex("/|(/[A-Za-z0-9_.:-]+)+")

    fun parseProbe(output: String): ServerCgroupProbe? {
        val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val head = lines.firstOrNull { it.startsWith("$PROBE_MARKER ") } ?: return null
        if (END_MARKER !in lines) return null
        val uid = head.split(' ').firstOrNull { it.startsWith("uid=") }?.removePrefix("uid=")?.toIntOrNull()
        var mount: String? = null
        var self: String? = null
        val adbd = mutableListOf<CgroupProcess>()
        val servers = mutableListOf<CgroupProcess>()
        val paths = linkedMapOf<String, CgroupPathAccess>()
        for (line in lines) {
            val f = line.split(' ')
            when (f[0]) {
                "CG2" -> mount = f.getOrNull(1)?.takeIf { PATH.matches(it) && it != "/" }
                "SELF" -> self = f.getOrNull(1)?.takeIf { PATH.matches(it) }
                "ADBD", "SRV" -> {
                    val pid = f.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: continue
                    // "SRV <pid> <ticks> <cg>"; an unreadable ticks or cgroup field collapses.
                    val ticks = f.getOrNull(2)?.toLongOrNull()
                    val cg = f.drop(2).lastOrNull { PATH.matches(it) }.orEmpty()
                    (if (f[0] == "ADBD") adbd else servers).add(CgroupProcess(pid, ticks, cg))
                }
                "P" -> {
                    val path = f.getOrNull(1)?.takeIf { PATH.matches(it) } ?: continue
                    val kv = f.drop(2).associate { it.substringBefore('=') to it.substringAfter('=') }
                    paths[normalize(path)] = CgroupPathAccess(
                        procsWritable = kv["procs"] == "w",
                        dirWritable = kv["dir"] == "w",
                        exists = kv["exists"] == "d",
                    )
                }
            }
        }
        return ServerCgroupProbe(uid, mount, self, adbd, servers, paths)
    }

    fun assess(probe: ServerCgroupProbe?): ServerCgroupAssessment {
        if (probe == null) return ServerCgroupAssessment(ServerCgroupVerdict.UNOBSERVED)
        val mount = probe.cgroup2Mount ?: return ServerCgroupAssessment(ServerCgroupVerdict.NO_CGROUP2)
        val server = when (probe.servers.size) {
            0 -> return ServerCgroupAssessment(ServerCgroupVerdict.NO_SERVER, cgroup2Mount = mount)
            1 -> probe.servers.single()
            else -> return ServerCgroupAssessment(ServerCgroupVerdict.MULTIPLE_SERVERS, cgroup2Mount = mount)
        }
        if (server.cgroup.isEmpty() || server.startTicks == null) {
            return ServerCgroupAssessment(ServerCgroupVerdict.UNOBSERVED, server, cgroup2Mount = mount)
        }
        val adbdGroups = probe.adbd.map { it.cgroup }.filter { it.isNotEmpty() }
        if (adbdGroups.isEmpty()) {
            return ServerCgroupAssessment(ServerCgroupVerdict.ADBD_UNOBSERVED, server, cgroup2Mount = mount)
        }
        val shared = adbdGroups.firstOrNull { it == server.cgroup }
            ?: return ServerCgroupAssessment(ServerCgroupVerdict.SEPARATE, server, adbdGroups.first(), cgroup2Mount = mount)

        val blockers = mutableListOf<String>()
        for (target in candidates(server.cgroup, probe.uid)) {
            val reasons = mutableListOf<String>()
            val create = mutableListOf<String>()
            val access = probe.paths[target]
            if (access == null) {
                reasons += "unobserved:$target"
            } else if (access.exists) {
                if (!access.procsWritable) reasons += "dst_procs_not_writable:$target"
            } else {
                // Walk up to the first existing ancestor; it must accept mkdir. A cgroup created by
                // a non-root writer is chowned to it by the kernel, so its procs is then writable.
                var missing = target
                while (true) {
                    create.add(0, missing)
                    val parent = parent(missing)
                    val parentAccess = probe.paths[parent]
                    if (parentAccess == null) { reasons += "unobserved:$parent"; break }
                    if (parentAccess.exists) {
                        if (!parentAccess.dirWritable) reasons += "parent_dir_not_writable:$parent"
                        break
                    }
                    missing = parent
                }
            }
            val ancestor = commonAncestor(server.cgroup, target)
            val ancestorAccess = probe.paths[ancestor]
            when {
                ancestorAccess == null -> reasons += "unobserved:$ancestor"
                !ancestorAccess.procsWritable -> reasons += "ancestor_procs_not_writable:$ancestor"
            }
            if (reasons.isEmpty()) {
                return ServerCgroupAssessment(
                    ServerCgroupVerdict.MIGRATABLE, server, shared, target, create, cgroup2Mount = mount,
                )
            }
            blockers += reasons.distinct()
        }
        return ServerCgroupAssessment(ServerCgroupVerdict.BLOCKED, server, shared, blockers = blockers.distinct(), cgroup2Mount = mount)
    }

    /** Preference order: a dedicated leaf nobody else's restart kills, then the root cgroup. */
    internal fun candidates(serverCgroup: String, uid: Int?): List<String> {
        val prefix = Regex("^(.*)/uid_[^/]+/pid_[^/]+$").find(serverCgroup)?.groupValues?.get(1)
        val dedicated = if (prefix != null && uid != null) listOf("$prefix/uid_$uid/$DEDICATED_LEAF") else emptyList()
        return dedicated + "/"
    }

    internal fun normalize(path: String): String = if (path == "/") "/" else path.trimEnd('/').ifEmpty { "/" }

    internal fun parent(path: String): String =
        normalize(path).substringBeforeLast('/', "").ifEmpty { "/" }

    internal fun commonAncestor(a: String, b: String): String {
        val x = a.split('/').filter(String::isNotEmpty)
        val y = b.split('/').filter(String::isNotEmpty)
        val common = x.zip(y).takeWhile { (p, q) -> p == q }.map { it.first }
        return if (common.isEmpty()) "/" else "/" + common.joinToString("/")
    }

    /**
     * Opt-in migration, embeddable inside a shell that already holds the start flock (fd 8).
     * Null unless [assessment] is MIGRATABLE. Re-checks the server's start ticks and source cgroup,
     * creates [ServerCgroupAssessment.create], writes the pid once, then re-reads
     * `/proc/<pid>/cgroup`: success is only the re-read showing the target with unchanged ticks.
     * Never uses `exit`, so a lock-holding caller continues after it.
     */
    fun migrationFragment(assessment: ServerCgroupAssessment): String? {
        if (assessment.verdict != ServerCgroupVerdict.MIGRATABLE) return null
        val server = assessment.server ?: return null
        val ticks = server.startTicks ?: return null
        val target = assessment.target ?: return null
        val mount = assessment.cgroup2Mount ?: return null
        val all = listOf(target, server.cgroup, mount) + assessment.create
        if (all.any { !PATH.matches(it) || it.contains("..") }) return null
        val q = SelfRestartPlan::shellQuote
        val procs = if (target == "/") "" else target
        // An empty `for … in ; do` list is not portable; the loop is emitted only when needed.
        val mkdirs = if (assessment.create.isEmpty()) ":" else
            "for cgm_d in ${assessment.create.joinToString(" ") { q(it) }}; do " +
                "[ -n \"\$cgm\" ] || [ -d \"\$cgm_root\$cgm_d\" ] || mkdir \"\$cgm_root\$cgm_d\" 2>/dev/null || " +
                "cgm=\"$MIGRATE_ABORT mkdir\"; done"
        return """
            cgm_root=${q(mount)}; cgm_p=${server.pid}; cgm_k=$ticks; cgm_src=${q(server.cgroup)}; cgm_dst=${q(target)}
            cgm_ticks() { sed -n 's/^.*) //p' "/proc/§cgm_p/stat" 2>/dev/null | awk '{print §20}'; }
            cgm_cg() { sed -n 's/^0:://p' "/proc/§cgm_p/cgroup" 2>/dev/null | head -n 1; }
            cgm=
            [ "§(cgm_ticks)" = "§cgm_k" ] || cgm="$MIGRATE_ABORT identity"
            [ -n "§cgm" ] || [ "§(cgm_cg)" = "§cgm_src" ] || cgm="$MIGRATE_ABORT moved"
            $mkdirs
            [ -n "§cgm" ] || [ -w "§cgm_root${procs}/cgroup.procs" ] || cgm="$MIGRATE_ABORT not_writable"
            if [ -z "§cgm" ]; then
              echo "§cgm_p" > "§cgm_root${procs}/cgroup.procs" 2>/dev/null; cgm_rc=§?
              cgm_now=§(cgm_cg); cgm_nk=§(cgm_ticks)
              if [ "§cgm_now" = "§cgm_dst" ] && [ "§cgm_nk" = "§cgm_k" ]; then cgm="$MIGRATE_OK §cgm_now"
              else cgm="$MIGRATE_FAILED rc=§cgm_rc now=§{cgm_now:-none}"; fi
            fi
            echo "§cgm"
        """.trimIndent().replace('§', '$')
    }

    /** Standalone form: the fragment under the shared start flock, so no start/regeneration interleaves. */
    fun buildMigrationCommand(assessment: ServerCgroupAssessment): String? {
        val fragment = migrationFragment(assessment) ?: return null
        return "{\n${ShizukuHealPlan.ACQUIRE_START_LOCK}\n" +
            "if [ \"\$lk\" = 1 ]; then\n$fragment\nelse echo \"$MIGRATE_ABORT lock\"; fi\n" +
            "} 8>>${ShizukuServerForms.START_LOCK_FILE}"
    }

    fun parseMigration(output: String): CgroupMigrationOutcome {
        val line = output.lineSequence().map(String::trim)
            .lastOrNull { it.startsWith("CGMIGRATE_") } ?: return CgroupMigrationOutcome.Unparsed
        return when {
            line.startsWith("$MIGRATE_OK ") -> line.removePrefix("$MIGRATE_OK ").trim()
                .takeIf { PATH.matches(it) }?.let { CgroupMigrationOutcome.Verified(it) }
                ?: CgroupMigrationOutcome.Unparsed
            line.startsWith("$MIGRATE_FAILED") -> CgroupMigrationOutcome.Failed(line.removePrefix(MIGRATE_FAILED).trim())
            line.startsWith("$MIGRATE_ABORT") -> CgroupMigrationOutcome.Aborted(line.removePrefix(MIGRATE_ABORT).trim())
            else -> CgroupMigrationOutcome.Unparsed
        }
    }
}
