package ai.closepaw.platform.virtualdisplay

import android.app.Activity
import android.os.Bundle

/** ADB-only fixture for observing a VD root task as its only activity finishes. */
class EmptyRootFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
