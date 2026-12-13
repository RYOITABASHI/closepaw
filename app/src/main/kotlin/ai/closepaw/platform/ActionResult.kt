package ai.closepaw.platform

/**
 * ActionResult — result of executing an atomic UIAction.
 *
 * Simplified: no ElementNotFound (platform doesn't know about elements,
 * returns Failure with descriptive reason). No exception field (log at source,
 * don't carry through layers).
 */
sealed interface ActionResult {

    /** Action executed successfully. */
    data class Success(val message: String = "Action completed") : ActionResult

    /** Action failed to execute. */
    data class Failure(val reason: String, val code: String? = null) : ActionResult

    /** Action was cancelled before completion. */
    data class Cancelled(val reason: String = "Action cancelled") : ActionResult
}

/** Failure codes shared by app launch implementations and the open_app tool. */
internal object AppLaunchFailureCode {
    const val OWNER_ON_MAIN_DISPLAY = "owner_on_main_display"
    const val TIER_BLOCKED = "tier_blocked"
    const val NOT_FOUND = "not_found"
    const val NOT_LAUNCHABLE = "not_launchable"
    const val UNVERIFIABLE = "unverifiable"
    const val LAUNCH_NOT_SURFACED = "launch_not_surfaced"
}
