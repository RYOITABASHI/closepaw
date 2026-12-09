package ai.closepaw.adb

import android.content.Context

internal const val LOCAL_ADB_DRILL_ENABLED = false

@Suppress("UNUSED_PARAMETER")
internal class LocalAdbHold(context: Context) {
    fun blocksReconnect(): Boolean = false
}
