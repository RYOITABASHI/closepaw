package ai.closepaw.platform.virtualdisplay

import ai.closepaw.platform.ActionResult
import ai.closepaw.platform.AppLaunchFailureCode

internal data class LaunchComponent(val packageName: String, val activityName: String)

/** Keeps the platform launch request and its checked identity together for one launch. */
internal class LaunchTargetBinding<T : Any>(
    private val packageName: String,
    resolve: () -> T?,
    identify: (T) -> LaunchComponent?,
) {
    private val resolved by lazy {
        resolve()?.let { it to identify(it) }
    }

    val target: T? get() = resolved?.first
    val component: LaunchComponent? get() = resolved?.second

    fun dispatchFailure(candidate: LaunchComponent?): ActionResult.Failure? {
        val checked = component
        if (checked != null && checked.packageName == packageName && checked == candidate) return null
        return ActionResult.Failure(
            "Launch target changed during dispatch: $packageName",
            AppLaunchFailureCode.UNVERIFIABLE,
        )
    }
}
