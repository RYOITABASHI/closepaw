package ai.closepaw.onboarding

import ai.closepaw.R
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PermissionStateMonitorTest {

    private fun derive(
        accessibility: Boolean,
        overlay: Boolean,
        batteryIgnoring: Boolean,
        batteryWasDone: Boolean = true,
    ) = PermissionStateMonitor.deriveRepairModel(
        accessibilityEnabled = accessibility,
        overlayEnabled = overlay,
        batteryIgnoringOptimizations = batteryIgnoring,
        batteryWasDone = batteryWasDone,
    )

    @Test
    fun `all granted returns null`() {
        assertThat(derive(true, true, true)).isNull()
    }

    @Test
    fun `accessibility missing is reported`() {
        val model = derive(accessibility = false, overlay = true, batteryIgnoring = true)!!
        assertThat(model.accessibilityMissing).isTrue()
        assertThat(model.overlayMissing).isFalse()
        assertThat(model.batteryMissing).isFalse()
        assertThat(model.primaryIssueRes).isEqualTo(R.string.permission_state_monitor_accessibility_disabled)
    }

    @Test
    fun `accessibility enabled in system settings suppresses repair during rebinding`() {
        val model = PermissionStateMonitor.deriveRepairModel(
            accessibilityEnabled = true,
            accessibilityBound = false,
            overlayEnabled = false,
            batteryIgnoringOptimizations = true,
            batteryWasDone = true,
        )!!
        assertThat(model.accessibilityMissing).isFalse()
        assertThat(model.overlayMissing).isTrue()
    }

    @Test
    fun `bound accessibility service suppresses repair while settings catch up`() {
        assertThat(PermissionStateMonitor.deriveRepairModel(
            accessibilityEnabled = false,
            accessibilityBound = true,
            overlayEnabled = true,
            batteryIgnoringOptimizations = true,
            batteryWasDone = true,
        )).isNull()
    }

    @Test
    fun `multiple missing permissions all reported`() {
        val model = derive(accessibility = false, overlay = false, batteryIgnoring = false)!!
        assertThat(model.accessibilityMissing).isTrue()
        assertThat(model.overlayMissing).isTrue()
        assertThat(model.batteryMissing).isTrue()
        assertThat(model.hasAnyIssue).isTrue()
        assertThat(model.primaryIssueRes).isEqualTo(R.string.permission_state_monitor_accessibility_disabled)
    }

    @Test
    fun `battery ignored when not done during onboarding`() {
        assertThat(derive(true, true, batteryIgnoring = false, batteryWasDone = false)).isNull()
    }

    @Test
    fun `overlay missing primary issue when accessibility ok`() {
        val model = derive(accessibility = true, overlay = false, batteryIgnoring = true)!!
        assertThat(model.accessibilityMissing).isFalse()
        assertThat(model.overlayMissing).isTrue()
        assertThat(model.primaryIssueRes).isEqualTo(R.string.permission_state_monitor_overlay_revoked)
    }
}
