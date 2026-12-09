package ai.closepaw.app

/**
 * Item 4 (recurrence-prevention bundle, 2026-12-09): when exactly one identified Shizuku server
 * exists and this live process holds no binder, first try to make the server (re)deliver its
 * binder to THIS process, and fall back to an app-process regeneration only when that fails.
 *
 * Mechanism: the app's own shell channel starts [ACTIVITY_CLASS], an invisible trampoline of our
 * own package: translucent theme with a fully transparent window, no content view, no title, no
 * animations, excluded from recents. It finishes in onPostResume (review D1: not in onCreate, and
 * not Theme.NoDisplay, which never resumes), so our live process briefly reports a resumed
 * foreground activity — the `onForegroundActivitiesChanged(..., true)` event the Shizuku server's
 * process observer (BinderSender) uses to send its binder to the app's
 * `rikka.shizuku.ShizukuProvider`. Verification is binder reception only (never the launch's exit
 * status). UNVERIFIED ON DEVICE: Shizuku 13.1.5's server-side delivery rule (BinderSender's process
 * observer and its per-pid dedupe, which may suppress a repeat delivery to a pid the server already
 * served) could not be checked here; keep this item marked unverified until a drill journals
 * `shizuku_binder_reaccepted` at least once. A non-delivery simply times out and the plan's next
 * step is [ReacceptNextStep.FALLBACK_REGENERATION].
 *
 * Pure policy: eligibility, a per-server-identity attempt budget with spacing, the verification
 * timeout and the outcome → next-step mapping. The ledger is keyed by `pid:startTicks`, so a new
 * server generation gets a fresh budget and a reused pid never inherits one.
 */
internal object BinderReacceptPlan {
    /** Fully-qualified trampoline class; the component is `<applicationId>/$ACTIVITY_CLASS`. */
    const val ACTIVITY_CLASS = "ai.closepaw.app.BinderReacceptActivity"

    /** Read-only provider method used by the shell sequence to observe attachment. */
    const val STATE_METHOD = "binderState"
    const val STATE_KEY = "binder"
    const val STATE_ATTACHED = "attached"
    const val STATE_UNAVAILABLE = "unavailable"

    const val MAX_ATTEMPTS_PER_SERVER = 2
    const val MIN_SPACING_MS = 60_000L
    const val VERIFY_TIMEOUT_MS = 10_000L
    const val VERIFY_POLL_MS = 250L

    /** Shell-side verification: polls of [STATE_METHOD], one per second (= [VERIFY_TIMEOUT_MS]). */
    const val SHELL_VERIFY_POLLS = 10

    private val PACKAGE = Regex("[A-Za-z0-9_.]+")
    private val AUTHORITY = Regex("[A-Za-z0-9_.]+")

    /**
     * Starts the trampoline without animation, without a user-leave hint, outside recents and
     * history. The activity's own manifest entry adds an empty task affinity so no existing task of
     * ours is brought forward. Exit status is not evidence of delivery.
     */
    fun launchCommand(packageName: String): String {
        require(packageName.matches(PACKAGE))
        return "am start -n $packageName/$ACTIVITY_CLASS --activity-no-animation --activity-no-user-action " +
            "--activity-exclude-from-recents --activity-no-history >/dev/null 2>&1 8>&- 9>&-"
    }

    /** Shell predicate: true iff the provider reports this process's binder attached. */
    fun shellAttachedCheck(authority: String): String {
        require(authority.matches(AUTHORITY))
        return "r=\$(timeout 5 content call --uri content://$authority --method $STATE_METHOD 2>/dev/null) && " +
            "[ \"\$r\" = 'Result: Bundle[{$STATE_KEY=$STATE_ATTACHED}]' ]"
    }

    /** The provider's reply value for a process-side binder ping. */
    fun stateFor(binderAlive: Boolean): String = if (binderAlive) STATE_ATTACHED else STATE_UNAVAILABLE

    /** Attempts so far against one server identity (`pid:startTicks`). */
    data class Ledger(
        val serverIdentity: String,
        val attempts: Int = 0,
        val lastAttemptWallMs: Long? = null,
    ) {
        fun attempted(nowWallMs: Long): Ledger = copy(attempts = attempts + 1, lastAttemptWallMs = nowWallMs)
    }

    enum class Decision(val code: String) {
        ATTEMPT("attempt"),
        SKIP_NOT_SINGLE_SERVER("not_single_server"),
        SKIP_ATTACHED("attached"),
        SKIP_REFUSED("refused"),
        SKIP_SPACING("spacing"),
        /** The identity's budget is spent: go straight to the regeneration fallback. */
        FALLBACK_REGENERATION("budget_spent"),
    }

    enum class ReacceptNextStep { ACCEPTED, FALLBACK_REGENERATION }

    fun identityKey(identity: ShizukuServerIdentity.Present): String = "${identity.pid}:${identity.startTicks}"

    /** The ledger for [identity]: the stored one if it names the same server, else a fresh one. */
    fun ledgerFor(stored: Ledger?, identity: ShizukuServerIdentity.Present): Ledger {
        val key = identityKey(identity)
        return stored?.takeIf { it.serverIdentity == key } ?: Ledger(key)
    }

    /**
     * [refused] is any coordinator write refusal (stopped, disabled, busy) — a re-accept is a write
     * to the foreground task stack and is never attempted while ClosePaw is busy or stopped.
     * Future attempt times count as recent so a backward clock jump cannot loosen spacing.
     */
    fun decide(
        inventory: ShizukuInventory,
        binderState: ShizukuBinderState,
        refused: Boolean,
        stored: Ledger?,
        nowWallMs: Long,
    ): Decision {
        val identity = (inventory as? ShizukuInventory.One)?.identity ?: return Decision.SKIP_NOT_SINGLE_SERVER
        if (binderState != ShizukuBinderState.UNAVAILABLE) return Decision.SKIP_ATTACHED
        if (refused) return Decision.SKIP_REFUSED
        val ledger = ledgerFor(stored, identity)
        if (ledger.attempts >= MAX_ATTEMPTS_PER_SERVER) return Decision.FALLBACK_REGENERATION
        val last = ledger.lastAttemptWallMs
        if (last != null && nowWallMs - last < MIN_SPACING_MS) return Decision.SKIP_SPACING
        return Decision.ATTEMPT
    }

    /** After an attempt: reception within [VERIFY_TIMEOUT_MS] is the only success evidence. */
    fun afterVerification(binderReceived: Boolean): ReacceptNextStep =
        if (binderReceived) ReacceptNextStep.ACCEPTED else ReacceptNextStep.FALLBACK_REGENERATION

    fun encode(ledger: Ledger): String =
        "${ledger.serverIdentity},${ledger.attempts},${ledger.lastAttemptWallMs ?: 0}"

    fun decode(value: String?): Ledger? {
        val parts = value?.split(',') ?: return null
        if (parts.size != 3) return null
        val identity = parts[0].takeIf { it.matches(Regex("[1-9][0-9]*:[0-9]+")) } ?: return null
        val attempts = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val last = parts[2].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return Ledger(identity, attempts, last.takeIf { it != 0L })
    }
}
