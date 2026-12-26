package ai.closepaw.platform.virtualdisplay

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.util.Log
import android.view.Display

/**
 * Display group of [display] (hidden DisplayInfo.displayGroupId); null when it cannot be read.
 * OWN_DISPLAY_GROUP is only a request: with the platform's separate-timeouts feature a VD without a
 * group name is put into the main screen's group 0 (seen on Android 17, One UI).
 */
internal fun displayGroupIdOf(display: Display): Int? = try {
    val infoClass = Class.forName("android.view.DisplayInfo")
    val info = infoClass.getDeclaredConstructor().newInstance()
    val valid = Display::class.java.getMethod("getDisplayInfo", infoClass).invoke(display, info) as Boolean
    if (valid) infoClass.getField("displayGroupId").getInt(info) else null
} catch (e: Exception) {
    null
} catch (e: LinkageError) {
    null
}

/**
 * Keeps the VD's own power group awake while the VD exists, so its apps stay resumed after the
 * phone's screen goes off.
 *
 * Only for a VD that really has its own display group: a screen wake lock acts on a whole group, so
 * on a VD in the main screen's group it would keep the main screen on and stop the phone from
 * locking by itself. [acquire] returns false in that case, and [LockedScreenHold] takes over.
 */
internal class VdKeepAwake(
        private val context: Context,
        private val groupIdOf: (Display) -> Int? = ::displayGroupIdOf,
) {
    private var lock: PowerManager.WakeLock? = null

    /** Whether [displayId] has its own display group and is now held awake. */
    @Synchronized
    fun acquire(displayId: Int): Boolean {
        release()
        // The main screen must never be held on, whatever id the caller has.
        if (displayId <= Display.DEFAULT_DISPLAY) return false
        return try {
            val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
            if (display == null) {
                Log.w(TAG, "displayId=$displayId not visible; VD may sleep with the screen off")
                return false
            }
            val group = groupIdOf(display)
            if (group == null || group == DEFAULT_DISPLAY_GROUP) {
                Log.i(TAG, "displayId=$displayId shares the main screen's group (group=$group)")
                return false
            }
            // PowerManager.newWakeLock takes the display id of the context it was obtained from.
            val power = context.createDisplayContext(display).getSystemService(PowerManager::class.java)
            @Suppress("DEPRECATION") // The only public lock level that keeps a display group awake.
            val held = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "closepaw:vd")
            held.setReferenceCounted(false)
            held.acquire()
            lock = held
            Log.i(TAG, "Holding displayId=$displayId awake flags=0x${display.flags.toString(16)} state=${display.state}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Keep-awake unavailable for displayId=$displayId", e)
            false
        }
    }

    @Synchronized
    fun release() {
        val held = lock ?: return
        lock = null
        try {
            held.release()
        } catch (e: Exception) {
            Log.w(TAG, "Keep-awake release failed", e)
        }
    }

    private companion object {
        const val TAG = "VdKeepAwake"
        const val DEFAULT_DISPLAY_GROUP = 0
    }
}
