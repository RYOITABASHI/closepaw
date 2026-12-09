package ai.closepaw.app

import android.content.Context
import android.content.SharedPreferences

/**
 * Durable F2 decision fields shared by maintenance and the RPC heartbeat.
 * [restarts24h] stays the F2 (non-co-death) count; co-death dispatches are counted apart in
 * [coDeathRestarts24h] (item 1), and [lastDeathClass] is the wire class of the latest classified
 * server death (null before any).
 */
internal data class SelfRestartDiagnostics(
    val lastDecision: String?,
    val decisionAtMs: Long?,
    val restarts24h: Int,
    val coDeathRestarts24h: Int = 0,
    val lastDeathClass: String? = null,
    /** Item 6: latest [ServerCgroupVerdict] (lowercase) of the running server; null before any probe. */
    val serverCgroup: String? = null,
) {
    companion object {
        internal const val PREFS = "mcp_shizuku_heal"
        internal const val HISTORY = "selfRestartHistory"
        private const val DECISION = "selfRestartDecision"

        /** Co-death dispatch history ([CoDeathHistory] wire form), never mixed into [HISTORY]. */
        internal const val CODEATH_HISTORY = "selfRestartCoDeathHistory"

        /** Latest [CoDeathEvidence.encode] record. */
        internal const val DEATH_CLASSIFICATION = "shizukuDeathClassification"

        /** CLOCK_BOOTTIME ms of the last pass that saw the server alive (classification window). */
        internal const val SERVER_ALIVE_UPTIME = "shizukuServerAliveUptimeMs"

        /** CLOCK_BOOTTIME ms of the last binder-dead callback (classification window end). */
        internal const val BINDER_DEAD_UPTIME = "shizukuBinderDeadUptimeMs"

        /** Item 6: latest server cgroup verdict, written by maintenance after each probe. */
        internal const val SERVER_CGROUP = "shizukuServerCgroupVerdict"

        /** Item 6: opt-in switch for the cgroup migration (default off until measured on device). */
        internal const val CGROUP_MIGRATION_ENABLED = "shizukuServerCgroupMigrationEnabled"

        /** Called by the heartbeat's IO worker, including when maintenance is disabled. */
        fun read(context: Context): SelfRestartDiagnostics {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return synchronized(prefs) {
                val decision = prefs.getString(DECISION, null)?.split(',', limit = 2)
                val history = SelfRestartPlan.parseHistory(prefs.getString(HISTORY, null))
                val coDeaths = CoDeathHistory.parse(prefs.getString(CODEATH_HISTORY, null))
                val now = System.currentTimeMillis()
                SelfRestartDiagnostics(
                    lastDecision = decision?.firstOrNull(),
                    decisionAtMs = decision?.getOrNull(1)?.toLongOrNull(),
                    restarts24h = SelfRestartPlan.recentHistory(history, now).size,
                    coDeathRestarts24h = CoDeathHistory.recent(coDeaths, now).size,
                    lastDeathClass = CoDeathEvidence.decode(prefs.getString(DEATH_CLASSIFICATION, null))
                        ?.deathClass?.wire,
                    serverCgroup = prefs.getString(SERVER_CGROUP, null),
                )
            }
        }

        fun writeDecision(editor: SharedPreferences.Editor, decision: SelfRestartDecision, atMs: Long) {
            editor.putString(DECISION, "${decision.name},$atMs")
        }

        fun writeDeathClassification(editor: SharedPreferences.Editor, evidence: CoDeathEvidence) {
            editor.putString(DEATH_CLASSIFICATION, evidence.encode())
        }

        fun readDeathClassification(prefs: SharedPreferences): CoDeathEvidence? =
            CoDeathEvidence.decode(prefs.getString(DEATH_CLASSIFICATION, null))
    }
}
