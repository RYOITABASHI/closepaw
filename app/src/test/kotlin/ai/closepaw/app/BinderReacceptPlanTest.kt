package ai.closepaw.app

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BinderReacceptPlanTest {
    private val server = ShizukuServerIdentity.Present(42, 172)
    private val one = ShizukuInventory.One(server)
    private val now = 1_000_000_000L

    private fun decide(
        inventory: ShizukuInventory = one,
        binder: ShizukuBinderState = ShizukuBinderState.UNAVAILABLE,
        refused: Boolean = false,
        ledger: BinderReacceptPlan.Ledger? = null,
        at: Long = now,
    ) = BinderReacceptPlan.decide(inventory, binder, refused, ledger, at)

    @Test fun onlyASingleIdentifiedServerIsEligible() {
        assertEquals(BinderReacceptPlan.Decision.ATTEMPT, decide())
        for (inventory in listOf(
            ShizukuInventory.Absent,
            ShizukuInventory.Unavailable,
            ShizukuInventory.Multiple(listOf(server, ShizukuServerIdentity.Present(43, 1))),
        )) {
            assertEquals(BinderReacceptPlan.Decision.SKIP_NOT_SINGLE_SERVER, decide(inventory = inventory))
        }
    }

    @Test fun aHeldBinderOrARefusalSkips() {
        assertEquals(BinderReacceptPlan.Decision.SKIP_ATTACHED, decide(binder = ShizukuBinderState.ATTACHED))
        assertEquals(BinderReacceptPlan.Decision.SKIP_ATTACHED, decide(binder = ShizukuBinderState.RECEIVED))
        assertEquals(BinderReacceptPlan.Decision.SKIP_REFUSED, decide(refused = true))
    }

    @Test fun attemptsAreSpacedAndBudgetedPerServerIdentity() {
        val first = BinderReacceptPlan.ledgerFor(null, server).attempted(now)
        assertEquals(BinderReacceptPlan.Decision.SKIP_SPACING, decide(ledger = first, at = now + 1_000))
        // A backward clock jump does not loosen spacing.
        assertEquals(BinderReacceptPlan.Decision.SKIP_SPACING, decide(ledger = first, at = now - 5_000))
        assertEquals(BinderReacceptPlan.Decision.ATTEMPT,
            decide(ledger = first, at = now + BinderReacceptPlan.MIN_SPACING_MS))
        val spent = first.attempted(now + BinderReacceptPlan.MIN_SPACING_MS)
        assertEquals(BinderReacceptPlan.MAX_ATTEMPTS_PER_SERVER, spent.attempts)
        assertEquals(BinderReacceptPlan.Decision.FALLBACK_REGENERATION, decide(ledger = spent, at = now + 3_600_000))
        // A new server generation (same pid, new start ticks) gets a fresh budget.
        val replaced = ShizukuInventory.One(ShizukuServerIdentity.Present(42, 999))
        assertEquals(BinderReacceptPlan.Decision.ATTEMPT, decide(inventory = replaced, ledger = spent))
        assertEquals(0, BinderReacceptPlan.ledgerFor(spent, replaced.identity).attempts)
    }

    @Test fun onlyReceptionCountsAsAccepted() {
        assertEquals(BinderReacceptPlan.ReacceptNextStep.ACCEPTED, BinderReacceptPlan.afterVerification(true))
        assertEquals(BinderReacceptPlan.ReacceptNextStep.FALLBACK_REGENERATION, BinderReacceptPlan.afterVerification(false))
        assertEquals(BinderReacceptPlan.VERIFY_TIMEOUT_MS, BinderReacceptPlan.SHELL_VERIFY_POLLS * 1_000L)
    }

    @Test fun ledgerRoundTrips() {
        val ledger = BinderReacceptPlan.Ledger("42:172", 1, now)
        assertEquals(ledger, BinderReacceptPlan.decode(BinderReacceptPlan.encode(ledger)))
        val fresh = BinderReacceptPlan.Ledger("42:172")
        assertEquals(fresh, BinderReacceptPlan.decode(BinderReacceptPlan.encode(fresh)))
        for (bad in listOf(null, "", "42:172,1", "x:1,1,0", "0:1,1,0", "42:172,-1,0", "42:172,1,x")) {
            assertNull(bad, BinderReacceptPlan.decode(bad))
        }
    }

    @Test fun shellFormsAreStrictAndParse() {
        val launch = BinderReacceptPlan.launchCommand("ai.closepaw")
        assertTrue(launch.startsWith("am start -n ai.closepaw/${BinderReacceptPlan.ACTIVITY_CLASS} --activity-no-animation"))
        assertTrue(launch.contains("--activity-no-user-action"))
        assertTrue(launch.endsWith("8>&- 9>&-"))
        val check = BinderReacceptPlan.shellAttachedCheck("ai.closepaw.mcpcredential")
        assertTrue(check.contains("--method ${BinderReacceptPlan.STATE_METHOD} "))
        assertTrue(check.endsWith("'Result: Bundle[{binder=attached}]' ]"))
        for (script in listOf(launch, "if $check; then :; fi")) {
            val process = ProcessBuilder("sh", "-n", "-c", script).redirectErrorStream(true).start()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        }
        assertFalse(runCatching { BinderReacceptPlan.launchCommand("ai.closepaw; reboot") }.isSuccess)
        assertFalse(runCatching { BinderReacceptPlan.shellAttachedCheck("a b") }.isSuccess)
    }

    @Test fun providerStateValues() {
        assertEquals(BinderReacceptPlan.STATE_ATTACHED, BinderReacceptPlan.stateFor(true))
        assertEquals(BinderReacceptPlan.STATE_UNAVAILABLE, BinderReacceptPlan.stateFor(false))
    }

    /** Review D1: the trampoline must really resume (translucent, finish after resume), stay invisible and shell-only. */
    @Test fun trampolineResumesInvisiblyAndStaysShellOnly() {
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        val entry = Regex("<activity\\s+android:name=\".app.BinderReacceptActivity\"[^>]*/>").find(manifest)?.value
        assertTrue("manifest entry missing", entry != null)
        entry!!
        assertTrue(entry.contains("android:theme=\"@style/Theme.ClosePaw.InvisibleTrampoline\""))
        assertFalse(entry.contains("Theme.NoDisplay"))
        assertTrue(entry.contains("android:exported=\"true\""))
        assertTrue(entry.contains("android:permission=\"android.permission.INTERACT_ACROSS_USERS_FULL\""))
        assertTrue(entry.contains("android:excludeFromRecents=\"true\""))
        assertTrue(entry.contains("android:noHistory=\"true\""))

        val themes = java.io.File("src/main/res/values/themes.xml").readText()
        val style = Regex("<style name=\"Theme.ClosePaw.InvisibleTrampoline\"[\\s\\S]*?</style>").find(themes)?.value
        assertTrue("trampoline style missing", style != null)
        style!!
        for (item in listOf(
            "<item name=\"android:windowIsTranslucent\">true</item>",
            "<item name=\"android:windowBackground\">@android:color/transparent</item>",
            "<item name=\"android:windowNoTitle\">true</item>",
            "<item name=\"android:windowAnimationStyle\">@null</item>",
            "<item name=\"android:backgroundDimEnabled\">false</item>",
        )) assertTrue(item, style.contains(item))
        assertFalse(style.contains("NoDisplay\">true"))

        val source = java.io.File("src/main/kotlin/ai/closepaw/app/BinderReacceptActivity.kt").readText()
        val onCreate = source.substringAfter("override fun onCreate(").substringBefore("override fun onPostResume(")
        assertFalse("must not finish in onCreate", onCreate.contains("finish()"))
        assertFalse("no content view", source.contains("setContentView"))
        val onPostResume = source.substringAfter("override fun onPostResume(").substringBefore("private fun ")
        assertTrue(onPostResume.contains("super.onPostResume()"))
        assertTrue(onPostResume.contains("finish()"))
        assertTrue(source.contains("overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)"))
        assertTrue(source.contains("overridePendingTransition(0, 0)"))
    }
}
