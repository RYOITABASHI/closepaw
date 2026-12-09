package ai.closepaw.app

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log

/**
 * Item 4 trampoline ([BinderReacceptPlan]). Review defect D1: a Theme.NoDisplay activity that
 * finishes in onCreate never resumes, so the process probably never reports a foreground activity
 * and Shizuku's BinderSender (which reacts to `onForegroundActivitiesChanged(..., true)`) would not
 * fire. This trampoline therefore:
 *  - uses the translucent `Theme.ClosePaw.InvisibleTrampoline` (fully transparent window, no title,
 *    no dim, no window animations) instead of Theme.NoDisplay;
 *  - sets no content view and also forces a transparent window background at runtime;
 *  - finishes in [onPostResume], i.e. only after it has been resumed, so the process is briefly
 *    reported as having a foreground activity;
 *  - suppresses open/close transitions (overrideActivityTransition on API 34+, else
 *    overridePendingTransition(0, 0)).
 *
 * It reads no extras and acts on nothing; success is judged only by binder reception. Manifest:
 * exported but restricted to shell/root/system by INTERACT_ACROSS_USERS_FULL, no-history, excluded
 * from recents, empty task affinity. UNVERIFIED ON DEVICE: whether the resumed-then-finished
 * trampoline makes Shizuku (re)deliver its binder (see [BinderReacceptPlan]).
 */
class BinderReacceptActivity : Activity() {
    private var finishing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        suppressTransitions()
        Log.i(TAG, "binder re-accept trampoline created pid=${Process.myPid()}")
    }

    override fun onPostResume() {
        super.onPostResume()
        if (finishing) return
        finishing = true
        Log.i(TAG, "binder re-accept trampoline resumed pid=${Process.myPid()}; finishing")
        finish()
        suppressTransitions()
    }

    private fun suppressTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransitionLegacy()
        }
    }

    @Suppress("DEPRECATION")
    private fun overridePendingTransitionLegacy() {
        overridePendingTransition(0, 0)
    }

    private companion object {
        const val TAG = "ClosePawMcpAudit"
    }
}
