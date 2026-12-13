package ai.closepaw.tool.impl

import android.util.Log
import ai.closepaw.app.goalFingerprint
import ai.closepaw.platform.AppInfo
import ai.closepaw.platform.AppLaunchFailureCode
import ai.closepaw.platform.ActionResult
import ai.closepaw.platform.virtualdisplay.VirtualDisplayPlatform
import ai.closepaw.protocol.AppTier
import ai.closepaw.tool.action.buildObservation
import ai.closepaw.tool.ToolExecutionContext
import ai.closepaw.tool.ToolExecutionResult
import ai.closepaw.tool.ToolInvocation
import ai.closepaw.tool.ToolObservation
import ai.closepaw.tool.ToolSpec
import ai.closepaw.tool.ValidationResult
import ai.closepaw.tool.appendReason
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * Well-known app aliases for name → package resolution.
 */
internal object AppAliases {
    val PACKAGE_MAP = mapOf(
        "google maps" to "com.google.android.apps.maps",
        "maps" to "com.google.android.apps.maps",
        "chrome" to "com.android.chrome",
        "google chrome" to "com.android.chrome",
        "browser" to "com.android.chrome",
        "gmail" to "com.google.android.gm",
        "email" to "com.google.android.gm",
        "youtube" to "com.google.android.youtube",
        "play store" to "com.android.vending",
        "google play" to "com.android.vending",
        "files" to "com.google.android.apps.nbu.files",
        "phone" to "com.android.dialer",
        "dialer" to "com.android.dialer",
        "camera" to "com.android.camera",
        "settings" to "com.android.settings",
        "messages" to "com.google.android.apps.messaging",
        "sms" to "com.google.android.apps.messaging",
        "contacts" to "com.android.contacts",
        "calendar" to "com.google.android.calendar",
        "clock" to "com.google.android.deskclock",
        "calculator" to "com.google.android.calculator",
        "photos" to "com.google.android.apps.photos",
        "drive" to "com.google.android.apps.docs",
        "keep" to "com.google.android.keep",
        "google keep" to "com.google.android.keep",
        "simple calendar" to "com.simplemobiletools.calendar.pro",
        "simple calendar pro" to "com.simplemobiletools.calendar.pro",
        "simple draw pro" to "com.simplemobiletools.draw.pro",
        "audio recorder" to "com.dimowner.audiorecorder",
        "pro expense" to "com.arduia.expense",
        "markor" to "net.gsantner.markor",
    )
}

/**
 * OpenAppTool — Launch an app by name.
 *
 * Simplified from the former AppControlTool (which also had list_apps, package_name, filter).
 * Aligned with every reference repo: single `app_name` parameter, no agent-facing package names.
 *
 * Resolution strategy (ordered):
 * 1. Foreground check — skip if already open
 * 2. Exact label match (case-insensitive)
 * 3. Label contains search term
 * 4. Well-known alias → package
 * 5. Package-name-shaped input → direct launch
 * 6. Fuzzy suggestions on failure
 */
class OpenAppTool : ToolSpec {

    companion object {
        private const val TAG = "OpenAppTool"
    }

    override val name: String = "open_app"

    override val description: String = """
Launch an app by name. Always use this to open apps — do NOT navigate the app drawer or home screen manually.
If the target app is already in the foreground, this returns success without relaunching it.
If the app is not found, suggestions will be provided.
""".trimIndent()

    override val parameterSchema: JSONObject by lazy {
        JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("agent_thought", JSONObject().apply {
                    put("type", "string")
                    put("description", "Brief reason for this action")
                })
                put("app_name", JSONObject().apply {
                    put("type", "string")
                    put("description", "Name of the app to open (e.g., 'Gmail', 'Settings', 'Chrome'). Case-insensitive.")
                })
                put("refuseIfOnMainDisplay", JSONObject().apply {
                    put("type", "boolean")
                    put("description", "For external virtual-display sessions, refuse if the app has a root task on the main display.")
                })
            })
            put("required", JSONArray(listOf("app_name")))
            put("additionalProperties", false)
        }
    }

    override fun validate(params: JSONObject): ValidationResult {
        val appName = params.optString("app_name", "").trim()
        if (appName.isEmpty()) {
            return ValidationResult.Invalid("open_app requires app_name")
        }
        if (params.has("refuseIfOnMainDisplay") && params.opt("refuseIfOnMainDisplay") !is Boolean) {
            return ValidationResult.Invalid("refuseIfOnMainDisplay must be a boolean")
        }
        return ValidationResult.Valid
    }

    override fun createInvocation(params: JSONObject): ToolInvocation {
        val appName = params.optString("app_name", "").trim()
        val agentThought = params.optString("agent_thought", "").trim()

        val desc = appendReason("Open app: $appName", agentThought)

        return OpenAppInvocation(params, desc, appName)
    }
}

/** The installed-app lookup and selection for a single open_app call. */
class OpenAppResolution internal constructor(
    internal val apps: List<AppInfo>,
    internal val match: AppInfo?,
    internal val exactPackageName: String? = null,
)

internal fun resolveOpenApp(
    appName: String,
    apps: List<AppInfo>,
    exactPackageName: String? = null,
): OpenAppResolution {
    if (exactPackageName != null) {
        val match = apps.find { it.packageName.equals(exactPackageName, ignoreCase = true) }
        return OpenAppResolution(apps, match, exactPackageName)
    }

    val searchTerm = appName.lowercase().trim()
    val aliasPackage = AppAliases.PACKAGE_MAP[searchTerm]
    val match = apps.find { it.label.equals(appName, ignoreCase = true) }
        ?: apps.find { it.label.contains(appName, ignoreCase = true) }
        ?: aliasPackage?.let { alias -> apps.find { it.packageName == alias } }
        ?: if ('.' in searchTerm) {
            apps.find { it.packageName.equals(searchTerm, ignoreCase = true) }
                ?: apps.find { it.packageName.contains(searchTerm, ignoreCase = true) }
        } else null
    return OpenAppResolution(apps, match)
}

/**
 * Executable invocation for opening an app.
 *
 * Handles name resolution, foreground check, launch, and post-launch screen capture.
 */
private class OpenAppInvocation(
    override val params: JSONObject,
    private val description: String,
    private val appName: String
) : ToolInvocation {

    companion object {
        private const val TAG = "OpenAppInvocation"
        private const val UI_SETTLE_DELAY_MS = 800L
        private const val SUGGESTION_LIMIT = 5
    }

    override val toolName: String = "open_app"

    override fun getDescription(): String = description

    override suspend fun execute(context: ToolExecutionContext): ToolExecutionResult {
        if (context.isCancelled()) {
            return ToolExecutionResult.Cancelled("Cancelled before execution")
        }

        val resolution = context.externalOpenAppResolution.takeIf { context.externalDriver }
            ?: resolveOpenApp(appName, context.platform.getInstalledApps())
        val match = resolution.match
        val exactPackageName = resolution.exactPackageName
        val argumentFingerprint = goalFingerprint(exactPackageName ?: appName)

        if (match == null) {
            Log.w(TAG, "App not found (argument $argumentFingerprint)")
            if (exactPackageName != null) {
                return ToolExecutionResult.Failure(
                    "App not found: '$exactPackageName'.",
                    code = AppLaunchFailureCode.NOT_FOUND,
                )
            }
            val suggestions = findSimilarApps(appName.lowercase().trim(), resolution.apps)
            val suggestionText = if (suggestions.isNotEmpty()) {
                "Similar apps: ${suggestions.joinToString(", ")}. Try again with the correct name."
            } else {
                "No similar apps found on this device."
            }
            return ToolExecutionResult.Failure(
                "App not found: '$appName'. $suggestionText",
                code = AppLaunchFailureCode.NOT_FOUND,
            )
        }

        val targetPackage = match.packageName
        Log.d(TAG, "Resolved app argument $argumentFingerprint")

        // --- Destination tier check: deny launch into BLOCKED apps ---
        val classifier = context.appClassifier
        if (classifier != null && classifier.classify(targetPackage) == AppTier.BLOCKED) {
            Log.w(TAG, "Denied open_app to BLOCKED package: $targetPackage")
            return ToolExecutionResult.Failure(
                "Cannot open '${match.label}': app is blocked by security policy.",
                code = AppLaunchFailureCode.TIER_BLOCKED,
            )
        }

        // --- Foreground check: skip re-launch if already open ---
        val vetoPlatform = if (context.externalDriver && params.opt("refuseIfOnMainDisplay") == true) {
            context.platform as? VirtualDisplayPlatform
        } else null
        val alreadyInForeground = context.platform.getCurrentPackageName() == targetPackage
        fun alreadyOpen(): ToolExecutionResult.Success {
            Log.d(TAG, "'${match.label}' is already in the foreground, skipping launch")
            return ToolExecutionResult.Success(
                output = "'${match.label}' is already in the foreground. No action needed."
            )
        }

        if (alreadyInForeground && vetoPlatform == null) return alreadyOpen()

        // --- Launch ---
        if (context.externalDriver && context.isCancelled()) {
            return ToolExecutionResult.Cancelled("Cancelled before launch")
        }
        val result = vetoPlatform?.launchApp(
            targetPackage, refuseIfOnMainDisplay = true, alreadyInForeground = alreadyInForeground,
        ) ?: context.platform.launchApp(targetPackage)
        if (context.externalDriver && result is ActionResult.Cancelled) {
            return ToolExecutionResult.Cancelled(result.reason)
        }

        return when (result) {
            is ActionResult.Success -> {
                if (alreadyInForeground) return alreadyOpen()
                delay(UI_SETTLE_DELAY_MS)

                val snapshot = try {
                    context.platform.captureScreen()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to capture screen after app launch", e)
                    null
                }

                val observation = snapshot?.let {
                    buildObservation(it, context.platform, context.appClassifier)
                }

                ToolExecutionResult.Success(
                    output = "Launched ${match.label} ($targetPackage)",
                    observation = observation
                )
            }
            is ActionResult.Failure -> ToolExecutionResult.Failure(
                "Failed to launch '${match.label}': ${result.reason}",
                code = result.code,
            )
            else -> ToolExecutionResult.Failure("Unexpected result: $result")
        }
    }

    // ---- Helpers ----

    /**
     * Find similar app names for error suggestions.
     *
     * Uses simple heuristics: prefix match, substring overlap, character similarity.
     */
    private fun findSimilarApps(
        searchTerm: String,
        apps: List<ai.closepaw.platform.AppInfo>,
        limit: Int = SUGGESTION_LIMIT
    ): List<String> {
        val term = searchTerm.lowercase()
        val termChars = term.toSet()

        data class ScoredApp(val label: String, val score: Int)

        val scored = apps.mapNotNull { app ->
            val label = app.label.lowercase()
            val score = when {
                // Prefix match (e.g. "gma" → "gmail")
                label.startsWith(term) || term.startsWith(label) -> 4
                // Substring match
                label.contains(term) || term.contains(label) -> 3
                // Package name contains term
                app.packageName.lowercase().contains(term) -> 2
                // Character overlap > 50%
                termChars.isNotEmpty() &&
                    termChars.intersect(label.toSet()).size > termChars.size / 2 -> 1
                else -> 0
            }
            if (score > 0) ScoredApp(app.label, score) else null
        }

        return scored
            .sortedByDescending { it.score }
            .take(limit)
            .map { it.label }
    }
}
