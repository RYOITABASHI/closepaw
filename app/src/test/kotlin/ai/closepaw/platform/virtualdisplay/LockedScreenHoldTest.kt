package ai.closepaw.platform.virtualdisplay

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LockedScreenHoldTest {
    /** A phone whose panel follows its wakefulness unless it was powered off. */
    private class Phone(var locked: Boolean, var interactive: Boolean) : LockedScreenDevice {
        var panel = interactive
        var held = false
        var calling = false
        var wakeWorks = true
        var panelOffWorks = true
        val calls = mutableListOf<String>()
        private var onChange: (() -> Unit)? = null
        val watched get() = onChange != null

        fun change(block: Phone.() -> Unit) { block(); onChange?.invoke() }

        override fun isLocked() = locked
        override fun isInteractive() = interactive
        override fun isPanelOn() = panel
        override fun isCallingUser() = calling
        override fun holdAwake(): Boolean { held = true; return true }
        override fun releaseHold() { held = false }
        override fun wake(): Boolean {
            calls += "wake"
            if (wakeWorks) { interactive = true; panel = true }
            return wakeWorks
        }
        override fun sleep(): Boolean { calls += "sleep"; interactive = false; panel = false; return true }
        override fun panelOff(): Boolean { calls += "off"; if (panelOffWorks) panel = false; return panelOffWorks }
        override fun panelReset(): Boolean { calls += "reset"; panel = interactive; return true }
        override fun watch(onChange: () -> Unit): () -> Unit {
            this.onChange = onChange
            return { this.onChange = null }
        }
    }

    private fun TestScope.holdOf(phone: Phone) = LockedScreenHold(phone, backgroundScope) {}

    private fun TestScope.tick() { advanceTimeBy(LockedScreenHold.TICK_MS + 1); runCurrent() }

    /** Long enough for a whole start of the hold after a tick. */
    private fun TestScope.settle() { repeat(3) { tick() } }

    @Test
    fun `a locked dark phone is awake with a dark panel when start returns`() = runTest {
        val phone = Phone(locked = true, interactive = false)
        holdOf(phone).start()
        assertThat(phone.calls).containsExactly("wake", "off").inOrder()
        assertThat(phone.interactive).isTrue()
        assertThat(phone.panel).isFalse()
        assertThat(phone.held).isTrue()
    }

    @Test
    fun `an unlocked phone is never held or woken, on or off`() = runTest {
        for (interactive in listOf(true, false)) {
            val phone = Phone(locked = false, interactive = interactive)
            val hold = holdOf(phone)
            hold.start()
            settle()
            assertThat(phone.held).isFalse()
            assertThat(phone.calls).isEmpty()
            hold.stop()
        }
    }

    @Test
    fun `a lit lock screen is left alone until it goes dark`() = runTest {
        val phone = Phone(locked = true, interactive = true)
        holdOf(phone).start()
        settle()
        assertThat(phone.calls).isEmpty()
        assertThat(phone.held).isFalse()
        phone.change { interactive = false; panel = false }
        settle()
        assertThat(phone.calls).containsExactly("wake", "off").inOrder()
    }

    @Test
    fun `a dark phone is held only once it has locked itself`() = runTest {
        val phone = Phone(locked = false, interactive = false)
        holdOf(phone).start()
        settle()
        assertThat(phone.held).isFalse()
        phone.locked = true
        settle()
        assertThat(phone.held).isTrue()
    }

    @Test
    fun `unlocking gives the panel back at once and ends the hold`() = runTest {
        val phone = Phone(locked = true, interactive = false)
        holdOf(phone).start()
        phone.change { locked = false }
        runCurrent()
        assertThat(phone.calls.last()).isEqualTo("reset")
        assertThat(phone.panel).isTrue()
        assertThat(phone.held).isFalse()
        settle()
        assertThat(phone.calls).containsExactly("wake", "off", "reset").inOrder()
    }

    @Test
    fun `the power button wins until the screen has been on again`() = runTest {
        val phone = Phone(locked = true, interactive = false)
        holdOf(phone).start()
        phone.change { interactive = false }
        settle()
        assertThat(phone.held).isFalse()
        assertThat(phone.calls).containsExactly("wake", "off").inOrder()
        // The user looks at the lock screen: it stays lit.
        phone.change { interactive = true; panel = true }
        settle()
        assertThat(phone.panel).isTrue()
        // It times out: the hold may start again.
        phone.change { interactive = false; panel = false }
        settle()
        assertThat(phone.held).isTrue()
        assertThat(phone.panel).isFalse()
    }

    @Test
    fun `a panel lit by the system is powered off again, but not forever`() = runTest {
        val phone = Phone(locked = true, interactive = false)
        holdOf(phone).start()
        phone.change { panel = true }
        runCurrent()
        assertThat(phone.panel).isFalse()
        assertThat(phone.held).isTrue()
        repeat(LockedScreenHold.MAX_RELIGHTS) { phone.change { panel = true }; runCurrent() }
        assertThat(phone.held).isFalse()
        assertThat(phone.calls.last()).isEqualTo("sleep")
        settle()
        assertThat(phone.held).isFalse()
    }

    @Test
    fun `a call gets a lit and awake phone`() = runTest {
        val phone = Phone(locked = true, interactive = false)
        holdOf(phone).start()
        phone.calling = true
        tick()
        assertThat(phone.calls.last()).isEqualTo("reset")
        assertThat(phone.panel).isTrue()
        assertThat(phone.interactive).isTrue()
        assertThat(phone.held).isFalse()
    }

    @Test
    fun `without a way to darken the panel the phone goes back to sleep`() = runTest {
        val phone = Phone(locked = true, interactive = false).apply { panelOffWorks = false }
        holdOf(phone).start()
        settle()
        assertThat(phone.calls).containsExactly("wake", "off", "sleep").inOrder()
        assertThat(phone.held).isFalse()
    }

    @Test
    fun `a phone that cannot be woken is not held`() = runTest {
        val phone = Phone(locked = true, interactive = false).apply { wakeWorks = false }
        holdOf(phone).start()
        settle()
        assertThat(phone.calls).containsExactly("wake")
        assertThat(phone.held).isFalse()
    }

    @Test
    fun `closing the display puts a locked phone back to sleep and stops watching`() = runTest {
        val phone = Phone(locked = true, interactive = false)
        val hold = holdOf(phone)
        hold.start()
        hold.stop()
        hold.stop()
        runCurrent()
        assertThat(phone.calls).containsExactly("wake", "off", "sleep").inOrder()
        assertThat(phone.held).isFalse()
        assertThat(phone.watched).isFalse()
    }

    @Test
    fun `a new display right after a close is held after the clean-up`() = runTest {
        val phone = Phone(locked = true, interactive = false)
        val hold = holdOf(phone)
        hold.start()
        hold.stop()
        hold.start()
        assertThat(phone.calls).containsExactly("wake", "off", "sleep", "wake", "off").inOrder()
        assertThat(phone.held).isTrue()
    }

    @Test
    fun `another session right after a close is held after the clean-up`() = runTest {
        val phone = Phone(locked = true, interactive = false)
        val first = holdOf(phone)
        first.start()
        first.stop()
        holdOf(phone).start()
        assertThat(phone.calls).containsExactly("wake", "off", "sleep", "wake", "off").inOrder()
        assertThat(phone.held).isTrue()
    }

    @Test
    fun `occasional relights over a long hold do not end it`() = runTest {
        val phone = Phone(locked = true, interactive = false)
        holdOf(phone).start()
        repeat(LockedScreenHold.MAX_RELIGHTS + 5) {
            phone.change { panel = true }
            repeat(LockedScreenHold.DARK_STEPS_TO_FORGET + 1) { tick() }
        }
        assertThat(phone.held).isTrue()
        assertThat(phone.panel).isFalse()
    }
}
