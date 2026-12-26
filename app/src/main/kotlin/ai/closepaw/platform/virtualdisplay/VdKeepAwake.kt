package ai.closepaw.platform.virtualdisplay

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.util.Log
import android.view.Display

/**
 * Keeps the VD's own power group awake while the VD exists, so its apps stay resumed after the
 * phone's screen goes off.
 *
 * The VD is created with OWN_DISPLAY_GROUP: its power group is separate from the main screen's,
 * and falls asleep on its own user-activity timeout. A screen wake lock taken through a context of
 * the VD applies to that group only. It never turns on, or keeps on, the main screen, and it does
 * not touch the keyguard. Fail-open: without the lock the VD behaves as before.
 */
internal class VdKeepAwake(private val context: Context) {
    private var lock: PowerManager.WakeLock? = null

    @Synchronized
    fun acquire(displayId: Int) {
        release()
        // The main screen must never be held on, whatever id the caller has.
        if (displayId <= Display.DEFAULT_DISPLAY) return
        try {
            val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
            if (display == null) {
                Log.w(TAG, "displayId=$displayId not visible; VD may sleep with the screen off")
                return
            }
            // PowerManager.newWakeLock takes the display id of the context it was obtained from.
            val power = context.createDisplayContext(display).getSystemService(PowerManager::class.java)
            @Suppress("DEPRECATION") // The only public lock level that keeps a display group awake.
            val held = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "closepaw:vd")
            held.setReferenceCounted(false)
            held.acquire()
            lock = held
            Log.i(TAG, "Holding displayId=$displayId awake flags=0x${display.flags.toString(16)} state=${display.state}")
        } catch (e: Exception) {
            Log.w(TAG, "Keep-awake unavailable for displayId=$displayId", e)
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
    }
}
