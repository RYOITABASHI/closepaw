package ai.closepaw.app

import ai.closepaw.mcp.McpCredentialPolicy
import ai.closepaw.mcp.McpSettingsStore
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Log

/**
 * Read-only MCP bearer token for the adb shell and root:
 * `adb shell content query --uri content://ai.closepaw.mcpcredential/token`.
 *
 * Lets an operator agent with an adb route (Hayato) recover the token with no owner action after
 * a lost credential file. Every other caller gets a SecurityException ([McpCredentialPolicy]).
 * Never creates or regenerates the token; logs only the caller uid and the outcome.
 *
 * Who "shell" (uid 2000) includes: the adb operator; any app the owner authorised in Shizuku (the
 * Shizuku server transacts as uid 2000); on-device wireless-adb clients (e.g. LADB, Termux adb to
 * localhost) once paired. Root (app id 0) and shell in every Android user
 * (uid % 100000 == 2000) are also admitted by [McpCredentialPolicy.isTrustedCaller]. [call]
 * (start authorisation / selfRestart / read-only binderState) is reachable by the same set.
 */
class McpCredentialProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        // Read the caller before clearing identity; Keystore and disk reads then run as this app.
        val uid = Binder.getCallingUid()
        if (!McpCredentialPolicy.isTrustedCaller(uid)) denied(uid)
        val appContext = context?.applicationContext ?: throw IllegalStateException("provider not attached")
        val identity = Binder.clearCallingIdentity()
        val decision = try {
            val store = McpSettingsStore(appContext)
            McpCredentialPolicy.decide(uid, uri.path, store::isEnabled, store::token)
        } catch (e: Exception) {
            McpCredentialPolicy.Decision.Empty("error(${e.javaClass.simpleName})")
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        val cursor = MatrixCursor(arrayOf(McpCredentialPolicy.COLUMN_TOKEN))
        when (decision) {
            McpCredentialPolicy.Decision.Denied -> denied(uid)
            is McpCredentialPolicy.Decision.Empty ->
                Log.i(TAG, "mcp credential uid=$uid outcome=empty(${decision.reason})")
            is McpCredentialPolicy.Decision.Token -> {
                Log.i(TAG, "mcp credential uid=$uid outcome=served")
                cursor.addRow(arrayOf<Any>(decision.token))
            }
        }
        return cursor
    }

    /**
     * Trusted watchdog calls enqueue recovery. Only the coordinator's dispatch shells can
     * consume a one-shot write authorization.
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uid = Binder.getCallingUid()
        if (!McpCredentialPolicy.isTrustedCaller(uid)) denied(uid)
        if (method == HealWatchdogPlan.START_METHOD || method == HealWatchdogPlan.RESTART_METHOD) {
            val identity = Binder.clearCallingIdentity()
            val decision = try {
                McpMaintenance.active?.authorizeCoordinatorWrite(method, arg) ?: "maintenance_inactive"
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            return Bundle().apply { putString(HealWatchdogPlan.DECISION_KEY, decision) }
        }
        if (method == BinderReacceptPlan.STATE_METHOD) {
            // Read-only: the atomic recovery sequence polls this to verify a binder re-accept.
            val identity = Binder.clearCallingIdentity()
            val state = try {
                McpMaintenance.active?.binderStateForShell() ?: "maintenance_inactive"
            } catch (e: Exception) {
                "error(${e.javaClass.simpleName})"
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            return Bundle().apply { putString(BinderReacceptPlan.STATE_KEY, state) }
        }
        if (method != HealWatchdogPlan.METHOD) return null
        val identity = Binder.clearCallingIdentity()
        val decision = try {
            McpMaintenance.active?.requestExternalSelfRestart() ?: "maintenance_inactive"
        } catch (e: Exception) {
            "error(${e.javaClass.simpleName})"
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        if (decision != ExternalSelfRestartPlan.NOT_NEEDED) {
            Log.i(TAG, "selfrestart uid=$uid decision=$decision")
        }
        return Bundle().apply { putString(HealWatchdogPlan.DECISION_KEY, decision) }
    }

    private fun denied(uid: Int): Nothing {
        Log.w(TAG, "mcp credential uid=$uid outcome=denied")
        throw SecurityException("MCP credential is readable from the adb shell only")
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("read-only")

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("read-only")

    private companion object {
        const val TAG = "ClosePawMcpAudit"
    }
}
