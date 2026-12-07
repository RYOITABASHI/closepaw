package ai.closepaw.app

import android.content.Context
import android.content.SharedPreferences

/** Durable F2 decision fields shared by maintenance and the RPC heartbeat. */
internal data class SelfRestartDiagnostics(
    val lastDecision: String?,
    val decisionAtMs: Long?,
    val restarts24h: Int,
) {
    companion object {
        internal const val PREFS = "mcp_shizuku_heal"
        internal const val HISTORY = "selfRestartHistory"
        private const val DECISION = "selfRestartDecision"

        /** Called by the heartbeat's IO worker, including when maintenance is disabled. */
        fun read(context: Context): SelfRestartDiagnostics {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return synchronized(prefs) {
                val decision = prefs.getString(DECISION, null)?.split(',', limit = 2)
                val history = SelfRestartPlan.parseHistory(prefs.getString(HISTORY, null))
                SelfRestartDiagnostics(
                    lastDecision = decision?.firstOrNull(),
                    decisionAtMs = decision?.getOrNull(1)?.toLongOrNull(),
                    restarts24h = SelfRestartPlan.recentHistory(history, System.currentTimeMillis()).size,
                )
            }
        }

        fun writeDecision(editor: SharedPreferences.Editor, decision: SelfRestartDecision, atMs: Long) {
            editor.putString(DECISION, "${decision.name},$atMs")
        }
    }
}
