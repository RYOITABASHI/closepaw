package ai.closepaw.platform.virtualdisplay

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.view.Display
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test

class VdLockedScreenTest {
    private val base = VirtualDisplayPlatform.DISPLAY_FLAGS
    private val focus = VD_FOCUS_ISOLATION_FLAGS
    private val unlocked = VD_ALWAYS_UNLOCKED_FLAG

    private fun attempts(optional: Int, accept: (Int) -> Boolean): List<Int> {
        val tried = mutableListOf<Int>()
        createWithOptionalFlags(base, optional) { flags -> tried += flags; if (accept(flags)) 7 else -1 }
        return tried
    }

    @Test
    fun `always unlocked is requested from API 33 and is not a required flag`() {
        assertThat(unlocked).isEqualTo(0x1000)
        assertThat(vdAlwaysUnlockedFlag(32)).isEqualTo(0)
        assertThat(vdAlwaysUnlockedFlag(33)).isEqualTo(unlocked)
        assertThat(base and unlocked).isEqualTo(0)
        // The platform ignores the flag without OWN_DISPLAY_GROUP.
        assertThat(base and 0x800).isEqualTo(0x800)
    }

    @Test
    fun `accepted flags take one attempt`() {
        assertThat(attempts(focus or unlocked) { true }).containsExactly(base or focus or unlocked)
    }

    @Test
    fun `a rejected always unlocked flag keeps focus isolation`() {
        assertThat(attempts(focus or unlocked) { it and unlocked == 0 })
            .containsExactly(base or focus or unlocked, base or unlocked, base or focus).inOrder()
    }

    @Test
    fun `rejected focus isolation keeps the always unlocked flag`() {
        assertThat(attempts(focus or unlocked) { it and focus == 0 })
            .containsExactly(base or focus or unlocked, base or unlocked).inOrder()
    }

    @Test
    fun `everything rejected ends with the flags used before`() {
        assertThat(attempts(focus or unlocked) { it == base }.last()).isEqualTo(base)
        assertThat(attempts(unlocked) { it == base }).containsExactly(base or unlocked, base).inOrder()
    }

    @Test
    fun `off and always-on clock count as a dark main screen`() {
        assertThat(isMainScreenDark(Display.STATE_OFF)).isTrue()
        assertThat(isMainScreenDark(Display.STATE_DOZE)).isTrue()
        assertThat(isMainScreenDark(Display.STATE_DOZE_SUSPEND)).isTrue()
        assertThat(isMainScreenDark(Display.STATE_ON)).isFalse()
        assertThat(isMainScreenDark(null)).isFalse()
    }

    @Test
    fun `keep awake locks the virtual display through its own context and releases once`() {
        val lock = mockk<PowerManager.WakeLock>(relaxed = true)
        val vdPower = mockk<PowerManager> { every { newWakeLock(any(), any()) } returns lock }
        val vdContext = mockk<Context> { every { getSystemService(PowerManager::class.java) } returns vdPower }
        val display = mockk<Display>(relaxed = true)
        val displays = mockk<DisplayManager> { every { getDisplay(112) } returns display }
        val context = mockk<Context> {
            every { getSystemService(DisplayManager::class.java) } returns displays
            every { createDisplayContext(display) } returns vdContext
        }
        val keepAwake = VdKeepAwake(context) { 3 }

        assertThat(keepAwake.acquire(112)).isTrue()
        keepAwake.release()
        keepAwake.release()

        verify(exactly = 1) { lock.acquire() }
        verify(exactly = 1) { lock.release() }
        // Never the service's own PowerManager: that one is bound to the main screen.
        verify(exactly = 0) { context.getSystemService(PowerManager::class.java) }
    }

    @Test
    fun `keep awake refuses a display in the main screen's group or an unknown group`() {
        val display = mockk<Display>(relaxed = true)
        val displays = mockk<DisplayManager> { every { getDisplay(112) } returns display }
        val context = mockk<Context> { every { getSystemService(DisplayManager::class.java) } returns displays }

        assertThat(VdKeepAwake(context) { 0 }.acquire(112)).isFalse()
        assertThat(VdKeepAwake(context) { null }.acquire(112)).isFalse()

        verify(exactly = 0) { context.createDisplayContext(any()) }
    }

    @Test
    fun `keep awake never locks the main screen and survives a missing display`() {
        val displays = mockk<DisplayManager> { every { getDisplay(any()) } returns null }
        val context = mockk<Context> { every { getSystemService(DisplayManager::class.java) } returns displays }
        val keepAwake = VdKeepAwake(context)

        keepAwake.acquire(Display.DEFAULT_DISPLAY)
        verify(exactly = 0) { displays.getDisplay(any()) }
        keepAwake.acquire(112)
        keepAwake.release()

        verify(exactly = 0) { context.createDisplayContext(any()) }
    }
}
