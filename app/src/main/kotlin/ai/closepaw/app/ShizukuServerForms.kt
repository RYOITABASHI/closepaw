package ai.closepaw.app

/**
 * Item 5 (recurrence-prevention bundle, 2026-12-09): the single identity of a Shizuku server,
 * shared by every start form and every count form so they can never disagree again.
 *
 * Diagnosis 2026-12-08: a server started without `--nice-name=shizuku_server` keeps
 * `/system/bin/app_process` as argv[0]; it was invisible to `pidof shizuku_server` and therefore to
 * the watchdog, the inventory probe and the witness (pid 2100 lived 20:33-21:03 uncounted).
 * Every count form now enumerates by name AND by class identity (an argv entry equal to
 * [ENTRY_CLASS]); every start form passes [NICE_NAME_ARG] and runs under [START_LOCK_FILE].
 */
internal object ShizukuServerForms {
    const val NICE_NAME = "shizuku_server"
    const val NICE_NAME_ARG = "--nice-name=$NICE_NAME"
    const val ENTRY_CLASS = "rikka.shizuku.server.ShizukuService"

    /** The flock every start (and every app-process regeneration) is serialized by. */
    const val START_LOCK_FILE = "/data/local/tmp/closepaw-shizuku-start.lock"

    /** Name of the shell function defined by [SERVER_PIDS_FUNCTION]. */
    const val SERVER_PIDS_FN = "cp_server_pids"

    /**
     * Defines `cp_server_pids`: prints every Shizuku server pid, one per line, numerically sorted and
     * unique, found by name (`pidof shizuku_server`) or by class identity.
     *
     * Class identity is checked only for processes whose argv[0] is app_process (a cheap single
     * `grep -l` over `/proc/<pid>/cmdline`; toybox grep stops at the first NUL, so the anchored match
     * sees argv[0] only), then confirmed by an exact, NUL-delimited argv entry equal to
     * [ENTRY_CLASS]. The escaped pattern keeps this script's own `sh -c` cmdline (and the start
     * supervisor's, whose argv[0] is `sh`) from ever matching. A named server's cmdline is rewritten
     * to "shizuku_server" by app_process, so it is found by the name half.
     */
    val SERVER_PIDS_FUNCTION: String = """
        $SERVER_PIDS_FN() {
          {
            pidof $NICE_NAME 2>/dev/null | tr ' ' '\n'
            for cp_f in §(grep -l -E '^(/system/bin/)?app_process' /proc/[0-9]*/cmdline 2>/dev/null); do
              cp_p=§{cp_f#/proc/}; cp_p=§{cp_p%/cmdline}
              if tr '\000' '\n' < "§cp_f" 2>/dev/null | grep -qx '${ENTRY_CLASS.replace(".", "\\.")}'; then
                echo "§cp_p"
              fi
            done
          } | grep -E '^[0-9]+§' | sort -un
        }
    """.trimIndent().replace('§', '$')
}
