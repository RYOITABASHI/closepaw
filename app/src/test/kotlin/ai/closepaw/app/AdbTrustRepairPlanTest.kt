package ai.closepaw.app

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AdbTrustRepairPlanTest {

    private fun attempt(
        paired: Boolean = true,
        connected: Boolean = false,
        userUnlocked: Boolean = true,
        shizukuReady: Boolean = true,
        safeToHeal: Boolean = true,
        stopped: Boolean = false,
        attemptsInLastHour: Int = 0,
        msSinceLastAttempt: Long? = null,
    ): Boolean = AdbTrustRepairPlan.shouldAttempt(
        paired = paired,
        connected = connected,
        userUnlocked = userUnlocked,
        shizukuReady = shizukuReady,
        safeToHeal = safeToHeal,
        stopped = stopped,
        attemptsInLastHour = attemptsInLastHour,
        msSinceLastAttempt = msSinceLastAttempt,
    )

    @Test
    fun `attempts when paired disconnected and every gate is green`() {
        assertThat(attempt()).isTrue()
    }

    @Test
    fun `never attempts without a stored identity`() {
        assertThat(attempt(paired = false)).isFalse()
    }

    @Test
    fun `never attempts while the channel is connected`() {
        assertThat(attempt(connected = true)).isFalse()
    }

    @Test
    fun `never attempts before first unlock because identity reads are credential protected`() {
        assertThat(attempt(userUnlocked = false)).isFalse()
    }

    @Test
    fun `never attempts without Shizuku because pairing rides its binder`() {
        assertThat(attempt(shizukuReady = false)).isFalse()
    }

    @Test
    fun `never attempts while healing is unsafe or stopped`() {
        assertThat(attempt(safeToHeal = false)).isFalse()
        assertThat(attempt(stopped = true)).isFalse()
    }

    @Test
    fun `hourly budget caps attempts`() {
        assertThat(attempt(attemptsInLastHour = AdbTrustRepairPlan.MAX_ATTEMPTS_PER_HOUR - 1)).isTrue()
        assertThat(attempt(attemptsInLastHour = AdbTrustRepairPlan.MAX_ATTEMPTS_PER_HOUR)).isFalse()
        assertThat(attempt(attemptsInLastHour = AdbTrustRepairPlan.MAX_ATTEMPTS_PER_HOUR + 3)).isFalse()
    }

    @Test
    fun `minimum interval spaces attempts out`() {
        assertThat(attempt(msSinceLastAttempt = AdbTrustRepairPlan.MIN_ATTEMPT_INTERVAL_MS - 1)).isFalse()
        assertThat(attempt(msSinceLastAttempt = AdbTrustRepairPlan.MIN_ATTEMPT_INTERVAL_MS)).isTrue()
        assertThat(attempt(msSinceLastAttempt = null)).isTrue()
    }

    @Test
    fun `verification is bounded with growing delays`() {
        assertThat(AdbTrustRepairPlan.VERIFY_ATTEMPTS).isAtLeast(2)
        assertThat(AdbTrustRepairPlan.VERIFY_DELAYS_MS).hasLength(AdbTrustRepairPlan.VERIFY_ATTEMPTS - 1)
        assertThat(AdbTrustRepairPlan.VERIFY_DELAYS_MS.asIterable().zipWithNext().all { (a, b) -> b > a })
            .isTrue()
    }
}
