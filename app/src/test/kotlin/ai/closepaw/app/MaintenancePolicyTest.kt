package ai.closepaw.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class MaintenancePolicyTest {
    @Test fun recoveryPlansFollowSettingAndBindState() {
        assertEquals(AccessibilityRecoveryPlan.APPEND, AccessibilityRecoveryPlan.decide(false, false))
        assertEquals(AccessibilityRecoveryPlan.APPEND, AccessibilityRecoveryPlan.decide(false, true))
        assertEquals(AccessibilityRecoveryPlan.NO_OP, AccessibilityRecoveryPlan.decide(true, true))
        assertEquals(AccessibilityRecoveryPlan.TOGGLE_REBIND, AccessibilityRecoveryPlan.decide(true, false))
    }

    @Test fun scanClaimsRespectTheWindowAndInFlightWork() {
        assertEquals(MaintenanceScanGate.CLAIM, MaintenanceScanGate.decide(0, null, false))
        assertEquals(MaintenanceScanGate.SKIP, MaintenanceScanGate.decide(59_999, 0, false))
        assertEquals(MaintenanceScanGate.JOIN, MaintenanceScanGate.decide(60_000, 0, true))
        assertEquals(MaintenanceScanGate.CLAIM, MaintenanceScanGate.decide(60_000, 0, false))
    }

    @Test fun wirelessDebuggingHealRequiresKnownDisabledStateAndSafetyGates() {
        fun allowed(
            setting: String? = "0",
            paired: Boolean = true,
            connected: Boolean = false,
            canWrite: Boolean = true,
            safeToHeal: Boolean = true,
        ) = AdbWifiHealPlan.shouldEnable(setting, paired, connected, canWrite, safeToHeal, 0, null)

        assertTrue(allowed())
        assertFalse(allowed(setting = null))
        assertFalse(allowed(setting = "1"))
        assertFalse(allowed(setting = "unexpected"))
        assertFalse(allowed(paired = false))
        assertFalse(allowed(connected = true))
        assertFalse(allowed(canWrite = false))
        assertFalse(allowed(safeToHeal = false))
    }

    @Test fun wirelessDebuggingHealHonorsAttemptIntervalAndHourlyBudget() {
        fun allowed(attempts: Int, elapsed: Long?) =
            AdbWifiHealPlan.shouldEnable("0", true, false, true, true, attempts, elapsed)

        assertTrue(allowed(0, null))
        assertFalse(allowed(1, 299_999L))
        assertTrue(allowed(3, 300_000L))
        assertFalse(allowed(4, 300_000L))
    }

    @Test fun shizukuHealRequiresADeadBinderAndIdleDisplay() {
        assertEquals(ShizukuHealPlan.NO_OP, ShizukuHealPlan.decide(true, false, true, 0, null))
        assertEquals(ShizukuHealPlan.NO_OP, ShizukuHealPlan.decide(false, true, true, 0, null))
        assertEquals(ShizukuHealPlan.NO_OP, ShizukuHealPlan.decide(false, false, false, 0, null))
    }

    @Test fun shizukuDispatchRequiresADeadBinderAndIdleDisplay() {
        assertEquals(
            false,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = true, pingAgeMs = 0L, maxPingAgeMs = 2_000L, vdSessionActive = false,
            ),
        )
        assertEquals(
            false,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = true, pingAgeMs = 0L, maxPingAgeMs = 2_000L, vdSessionActive = true,
            ),
        )
        assertEquals(
            false,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = true, pingAgeMs = 2_001L, maxPingAgeMs = 2_000L, vdSessionActive = false,
            ),
        )
        assertEquals(
            false,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = true, pingAgeMs = 2_001L, maxPingAgeMs = 2_000L, vdSessionActive = true,
            ),
        )
        assertEquals(
            true,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = false, pingAgeMs = 0L, maxPingAgeMs = 2_000L, vdSessionActive = false,
            ),
        )
        assertEquals(
            false,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = false, pingAgeMs = 0L, maxPingAgeMs = 2_000L, vdSessionActive = true,
            ),
        )
        assertEquals(
            true,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = false, pingAgeMs = 2_000L, maxPingAgeMs = 2_000L, vdSessionActive = false,
            ),
        )
        assertEquals(
            false,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = false, pingAgeMs = 2_000L, maxPingAgeMs = 2_000L, vdSessionActive = true,
            ),
        )
        assertEquals(
            false,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = false, pingAgeMs = 2_001L, maxPingAgeMs = 2_000L, vdSessionActive = false,
            ),
        )
        assertEquals(
            false,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = false, pingAgeMs = 2_001L, maxPingAgeMs = 2_000L, vdSessionActive = true,
            ),
        )
        assertEquals(
            false,
            ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = false, pingAgeMs = Long.MAX_VALUE, maxPingAgeMs = 2_000L, vdSessionActive = false,
            ),
        )
    }

    @Test fun shizukuUnknownIdentityHasUnknownDispositionRegardlessOfStartRoute() {
        for (route in listOf(true, false, null)) {
            assertEquals(ShizukuHealDisposition.PROBE_UNKNOWN, ShizukuHealPlan.disposition(null, route))
        }
    }

    @Test fun shizukuPresentServerIsAliveButUnreachableRegardlessOfStartRoute() {
        val identity = ShizukuServerIdentity.Present(123, 456)
        for (route in listOf(true, false, null)) {
            assertEquals(ShizukuHealDisposition.ALIVE_BUT_UNREACHABLE, ShizukuHealPlan.disposition(identity, route))
        }
    }

    @Test fun shizukuAbsentServerWithUnknownRouteHasUnknownDisposition() {
        assertEquals(
            ShizukuHealDisposition.PROBE_UNKNOWN,
            ShizukuHealPlan.disposition(ShizukuServerIdentity.Absent, null),
        )
    }

    @Test fun shizukuAbsentServerWithPresentRouteCanStart() {
        assertEquals(
            ShizukuHealDisposition.START_SERVER,
            ShizukuHealPlan.disposition(ShizukuServerIdentity.Absent, true),
        )
    }

    @Test fun shizukuAbsentServerWithMissingRouteReportsMissingRoute() {
        assertEquals(
            ShizukuHealDisposition.START_ROUTE_MISSING,
            ShizukuHealPlan.disposition(ShizukuServerIdentity.Absent, false),
        )
    }

    @Test fun shizukuStartRouteParsing() {
        val cp = "/data/app/~~Hq6f==/moe.shizuku.privileged.api-y4p0==" // codePath shape incl. '~' and '='
        assertEquals(
            ShizukuRouteProbe.Available(cp),
            ShizukuHealPlan.parseStartRoute("EXTRACTED $cp\n"),
        )
        assertEquals(ShizukuRouteProbe.Missing, ShizukuHealPlan.parseStartRoute("MISSING\n"))
        for (invalid in listOf("", "garbage", "PRESENT", "SCRIPT $cp", "EXTRACTED", "EXTRACTED /sdcard/x", "EXTRACTED $cp\nSCRIPT $cp")) {
            assertEquals(invalid, null, ShizukuHealPlan.parseStartRoute(invalid))
        }
    }

    @Test fun shizukuStartRouteProbeRequiresExtractedLibraries() {
        val probe = ShizukuHealPlan.START_ROUTE_PROBE_COMMAND
        assertEquals(true, probe.contains(ShizukuHealPlan.RESOLVE_INSTALL_FRAGMENT))
        assertEquals(false, probe.contains("start.sh"))
        assertEquals(true, ShizukuHealPlan.RESOLVE_INSTALL_FRAGMENT.contains("libshizuku.so"))
        assertEquals(true, ShizukuHealPlan.RESOLVE_INSTALL_FRAGMENT.contains("dumpsys package $SHIZUKU_PACKAGE"))
    }

    @Test fun shizukuIdentityParsing() {
        assertEquals(ShizukuServerIdentity.Absent, ShizukuHealPlan.parseServerIdentity("ABSENT\n"))
        assertEquals(ShizukuServerIdentity.Present(123, 456), ShizukuHealPlan.parseServerIdentity("123 456\n"))
        for (invalid in listOf("UNKNOWN", "", "abc def", "0 5", "12", "1 2 3", "1 -1")) {
            assertEquals(invalid, null, ShizukuHealPlan.parseServerIdentity(invalid))
        }
    }

    @Test fun shizukuHealCommandRevalidatesIdentityOnDevice() {
        val command = ShizukuHealPlan.buildHealCommand("ai.closepaw.mcpcredential", "a".repeat(32))
        assertEquals(true, command.contains(ShizukuInventory.PROBE_COMMAND))
        assertEquals(true, command.contains("if [ \"\$current\" != ABSENT ]; then"))
        // Identity is re-checked before anything is started.
        assertEquals(true, command.indexOf(ShizukuHealPlan.HEAL_ABORT_MARKER) < command.indexOf("sleep 3"))
        assertEquals(false, command.contains("kill"))
        // Success is a live pid, failure is classified from the crash buffer, never from an exit code.
        assertEquals(true, command.contains("pidof shizuku_server"))
        assertEquals(true, command.contains("logcat -b crash -d -T"))
        // "&;" is a POSIX sh syntax error; background starts must be grouped.
        assertEquals(false, Regex("&\\s*;").containsMatchIn(command))
        assertEquals(true, ShizukuHealPlan.IDENTITY_PROBE_COMMAND.contains("pidof shizuku_server"))
        assertEquals(true, ShizukuHealPlan.IDENTITY_PROBE_COMMAND.contains("/proc/"))
    }

    @Test fun healStartsOnlyUnderTheSharedStartLockAndRechecksInside() {
        val command = ShizukuHealPlan.buildHealCommand("ai.closepaw.mcpcredential", "a".repeat(32))
        assertEquals(true, command.contains(ShizukuHealPlan.ACQUIRE_START_LOCK))
        assertEquals(true, command.endsWith("} 8>>${ShizukuHealPlan.START_LOCK_FILE}"))
        // The identity re-check happens after the lock is taken.
        assertEquals(true, command.indexOf("flock -n 8") < command.indexOf(ShizukuInventory.PROBE_COMMAND))
        assertEquals(true, command.contains("8>&- 9>&-"))
    }

    @Test fun extractedRouteStartsADetachedServerFromTheExtractedLibraries() {
        val command = ShizukuHealPlan.buildHealCommand("ai.closepaw.mcpcredential", "a".repeat(32))
        assertEquals(true, command.contains("CLASSPATH=\"\$cp/base.apk\" /system/bin/app_process"))
        assertEquals(true, command.contains("-Djava.class.path=\"\$cp/base.apk\""))
        assertEquals(true, command.contains("-Dshizuku.library.path=\"\$lib\""))
        assertEquals(true, command.contains("--nice-name=shizuku_server"))
        assertEquals(true, command.contains("rikka.shizuku.server.ShizukuService"))
        assertEquals(false, command.contains("base.apk!/"))
        assertEquals(false, command.contains("start.sh"))
    }

    @Test fun startOutcomesAreParsedFromMarkers() {
        val cp = "/data/app/~~a==/moe.shizuku.privileged.api-b=="
        assertEquals(ShizukuStartOutcome.Unparsed, ShizukuHealPlan.parseStartOutcome("HEAL_STARTED 4321\n"))
        assertEquals(ShizukuStartOutcome.Started(ShizukuServerIdentity.Present(4321, 4322)),
            ShizukuHealPlan.parseStartOutcome("HEAL_STARTED 4321 4322\n"))
        assertEquals(ShizukuStartOutcome.Unparsed, ShizukuHealPlan.parseStartOutcome("HEAL_STARTED x\n"))
        assertEquals(ShizukuStartOutcome.IdentityAborted, ShizukuHealPlan.parseStartOutcome("HEAL_ABORT_IDENTITY\n"))
        assertEquals(ShizukuStartOutcome.RouteGone, ShizukuHealPlan.parseStartOutcome("HEAL_ROUTE_GONE\n"))
        assertEquals(ShizukuStartOutcome.TerminalLinkError(cp), ShizukuHealPlan.parseStartOutcome("HEAL_TERMINAL_LINK $cp\n"))
        assertEquals(ShizukuStartOutcome.TerminalLinkError(null), ShizukuHealPlan.parseStartOutcome("HEAL_TERMINAL_LINK \n"))
        assertEquals(ShizukuStartOutcome.Died, ShizukuHealPlan.parseStartOutcome("HEAL_DIED\n"))
        assertEquals(ShizukuStartOutcome.StartDenied, ShizukuHealPlan.parseStartOutcome("HEAL_START_DENIED\n"))
        assertEquals(ShizukuStartOutcome.Unparsed, ShizukuHealPlan.parseStartOutcome(""))
        assertEquals(ShizukuStartOutcome.Unparsed, ShizukuHealPlan.parseStartOutcome("info: start.sh begin\n"))
    }

    @Test fun terminalSignatureMatchesOnlyShizukuLibraries() {
        val signature = Regex(ShizukuHealPlan.TERMINAL_LINK_SIGNATURE)
        val shizuku = "java.lang.UnsatisfiedLinkError: dlopen failed: library " +
            "\"/data/app/~~a==/moe.shizuku.privileged.api-b==/base.apk!/lib/arm64-v8a/librish.so\" not found"
        assertEquals(true, signature.containsMatchIn(shizuku))
        assertEquals(true, signature.containsMatchIn("java.lang.UnsatisfiedLinkError: couldn't find libshizuku.so"))
        assertEquals(false, signature.containsMatchIn("java.lang.UnsatisfiedLinkError: dlopen failed: libfoo.so not found"))
        assertEquals(false, signature.containsMatchIn("moe.shizuku.privileged.api crashed: NullPointerException"))
        val command = ShizukuHealPlan.buildHealCommand("ai.closepaw.mcpcredential", "a".repeat(32))
        assertEquals(true, command.contains("grep -qE '${ShizukuHealPlan.TERMINAL_LINK_SIGNATURE}'"))
    }

    @Test fun terminalStateIsReprobedOnItsOwnScheduleWithoutUsingStartAttempts() {
        val interval = ShizukuHealPlan.TERMINAL_RECHECK_INTERVAL_MS
        assertEquals(true, ShizukuHealPlan.terminalRecheckDue(false, 10, 9))
        assertEquals(true, ShizukuHealPlan.terminalRecheckDue(true, 10, null))
        assertEquals(false, ShizukuHealPlan.terminalRecheckDue(true, interval - 1, 0))
        assertEquals(true, ShizukuHealPlan.terminalRecheckDue(true, interval, 0))
    }

    @Test fun selfRestartLatchRefusesStartsOnlyWhileEngaged() {
        SelfRestartLatch.release()
        assertEquals(false, SelfRestartLatch.isEngaged(1_000))
        SelfRestartLatch.engage(1_000, 30_000)
        assertEquals(true, SelfRestartLatch.isEngaged(30_999))
        assertEquals(false, SelfRestartLatch.isEngaged(31_000))
        SelfRestartLatch.engage(1_000, 30_000)
        SelfRestartLatch.release()
        assertEquals(false, SelfRestartLatch.isEngaged(1_001))
    }

    @Test fun terminalFailureBlocksOnlyTheSameInstall() {
        val cp = "/data/app/~~a==/moe.shizuku.privileged.api-b=="
        assertEquals(true, ShizukuHealPlan.startBlockedByTerminal(cp, cp))
        assertEquals(false, ShizukuHealPlan.startBlockedByTerminal(cp, "/data/app/~~c==/moe.shizuku.privileged.api-d=="))
        assertEquals(false, ShizukuHealPlan.startBlockedByTerminal(null, cp))
        assertEquals(false, ShizukuHealPlan.startBlockedByTerminal(cp, null))
    }

    @Test fun selfRestartDispatchesTwicePerIncidentAndEnforcesFiveMinuteSpacing() {
        val first = 100_000_000L
        val second = first + SelfRestartPlan.MIN_INTERVAL_MS
        val incident = SelfRestartIncident(first - 120_000)
        val afterFirst = incident.dispatched(first)
        assertEquals(SelfRestartDecision.DISPATCH, SelfRestartPlan.decide(0, false, true, first, emptyList(), incident))
        assertEquals(SelfRestartDecision.SKIP_INTERVAL,
            SelfRestartPlan.decide(0, false, true, second - 1, listOf(first), afterFirst))
        assertEquals(SelfRestartDecision.SKIP_INTERVAL,
            SelfRestartPlan.decide(0, false, true, first - 1, listOf(first), afterFirst))
        assertEquals(SelfRestartDecision.DISPATCH,
            SelfRestartPlan.decide(0, false, true, second, listOf(first), afterFirst))
        assertEquals(SelfRestartDecision.SKIP_INCIDENT_BUDGET, SelfRestartPlan.decide(
            0, false, true, second + SelfRestartPlan.DAY_MS, listOf(first, second), afterFirst.dispatched(second),
        ))
    }

    @Test fun stableAttachmentClosesTheIncidentAndRestoresItsBudget() {
        val window = SelfRestartAttachmentWindow()
        val start = 100_000_000L
        val incident = SelfRestartIncident(start - 600_000).dispatched(start - 300_000).dispatched(start)
        val end = SelfRestartPlan.STABLE_ATTACHMENT_MS
        assertEquals(incident, window.updateIncident(incident, true, 0, start))
        assertEquals(incident, window.updateIncident(incident, true, end - 1, start + end - 1))
        assertEquals(null, window.updateIncident(incident, true, end, start + end))

        val next = start + end + 1
        val nextIncident = window.updateIncident(null, false, end + 1, next)
        assertEquals(SelfRestartIncident(next), nextIncident)
        assertEquals(SelfRestartDecision.DISPATCH,
            SelfRestartPlan.decide(0, false, true, next, listOf(start - 300_000, start), nextIncident))
    }

    @Test fun binderDeathBetweenSamplesUsesTheCompletedAttachmentWindow() {
        val window = SelfRestartAttachmentWindow()
        val start = 100_000_000L
        val incident = SelfRestartIncident(start - 300_000).dispatched(start)
        val end = SelfRestartPlan.STABLE_ATTACHMENT_MS

        window.updateIncident(incident, true, 0, start)
        window.binderDied(end - 1)
        assertEquals(incident, window.updateIncident(incident, false, end, start + end))

        window.updateIncident(incident, true, end, start + end)
        window.binderDied(2 * end)
        val detachedAt = start + 2 * end
        assertEquals(SelfRestartIncident(detachedAt),
            window.updateIncident(incident, false, 2 * end, detachedAt))
    }

    @Test fun briefAttachmentAndRepeatedFlappingDoNotRestoreTheBudget() {
        val window = SelfRestartAttachmentWindow()
        val start = 100_000_000L
        val incident = SelfRestartIncident(start - 600_000).dispatched(start - 300_000).dispatched(start)
        val end = SelfRestartPlan.STABLE_ATTACHMENT_MS
        assertEquals(incident, window.updateIncident(incident, true, 0, start))
        assertEquals(incident, window.updateIncident(incident, false, end - 1, start + end - 1))
        assertEquals(incident, window.updateIncident(incident, true, end, start + end))
        assertEquals(incident, window.updateIncident(incident, true, 2 * end - 1, start + 2 * end - 1))
        assertEquals(incident, window.updateIncident(incident, false, 2 * end, start + 2 * end))
        assertEquals(SelfRestartDecision.SKIP_INCIDENT_BUDGET,
            SelfRestartPlan.decide(0, false, true, start + 2 * end, listOf(start - 300_000, start), incident))
    }

    @Test fun legacyHistorySeedsOnlyTheGlobalGuardAndEntriesExpireAt24Hours() {
        val now = 10 * SelfRestartPlan.DAY_MS
        val history = SelfRestartPlan.parseHistory("${now - 60_000},${now - 1}")
        val newIncident = SelfRestartAttachmentWindow().updateIncident(null, false, 0, now)
        assertEquals(SelfRestartIncident(now), newIncident)
        assertEquals(SelfRestartDecision.DISPATCH, SelfRestartPlan.decide(0, false, true, now, history, newIncident))

        val six = List(6) { now - (it + 1) * 3_600_000L }
        assertEquals(SelfRestartDecision.SKIP_BUDGET, SelfRestartPlan.decide(0, false, true, now, six, newIncident))
        assertEquals(SelfRestartDecision.DISPATCH, SelfRestartPlan.decide(
            0, false, true, six.last() + SelfRestartPlan.DAY_MS, six, newIncident,
        ))
    }

    @Test fun selfRestartPreservesRunVdAndAdbGateOrdering() {
        val now = 100_000_000L
        val history = List(6) { now - (it + 1) * 3_600_000L }
        val recent = SelfRestartIncident(now).dispatched(now)
        assertEquals(SelfRestartDecision.SKIP_ACTIVE_RUNS, SelfRestartPlan.decide(1, true, false, now, history, recent))
        assertEquals(SelfRestartDecision.SKIP_VD_BUSY, SelfRestartPlan.decide(0, true, false, now, history, recent))
        assertEquals(SelfRestartDecision.SKIP_INTERVAL, SelfRestartPlan.decide(0, false, false, now, history, recent))
        assertEquals(SelfRestartDecision.SKIP_BUDGET, SelfRestartPlan.decide(0, false, false, now, history, null))
        assertEquals(SelfRestartDecision.SKIP_ADB, SelfRestartPlan.decide(0, false, false, now, emptyList(), null))
    }

    @Test fun selfRestartHistoryRoundTripsAndStaysBounded() {
        val now = 10 * SelfRestartPlan.DAY_MS
        assertEquals(listOf(1L, 2L), SelfRestartPlan.parseHistory("1, 2,x,"))
        assertEquals(emptyList<Long>(), SelfRestartPlan.parseHistory(null))
        val stored = SelfRestartPlan.appendHistory(listOf(now - SelfRestartPlan.DAY_MS - 1, now - 10, now - 5, now - 1), now)
        assertEquals(listOf(now - 10, now - 5, now - 1, now), SelfRestartPlan.parseHistory(stored))
    }

    @Test fun selfRestartCommandIsDetachedAndPreservesOtherServices() {
        val command = SelfRestartPlan.buildCommand(
            "ai.closepaw",
            AccessibilityServiceSetting.AGENT,
            aliases = listOf(AccessibilityServiceSetting.AGENT_SHORT),
        )
        // Survives ClosePaw's early stream close: double fork, SIGHUP ignored, reply after a wait.
        assertEquals(true, command.startsWith("( nohup setsid sh -c '"))
        assertEquals(true, command.endsWith("& ) ; sleep 1; echo ${SelfRestartPlan.DISPATCHED_MARKER}"))
        assertEquals(true, command.contains("sh -c 'sleep 2; am force-stop"))
        assertEquals(true, command.contains("am force-stop ai.closepaw"))
        assertEquals(true, command.indexOf("am force-stop") < command.indexOf("settings put secure accessibility_enabled 1"))
        assertEquals(false, command.contains("am start"))
        assertEquals(false, command.contains("monkey"))
        assertEquals(false, command.contains("kill"))
        assertThrows(IllegalArgumentException::class.java) {
            SelfRestartPlan.buildCommand("ai.closepaw; reboot", AccessibilityServiceSetting.AGENT)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SelfRestartPlan.buildCommand("ai.closepaw", "ai.closepaw/x'; reboot")
        }
    }

    @Test fun watchdogProbeReportsResidency() {
        assertEquals(WatchdogResidency.Resident(77), HealWatchdogPlan.parseProbe("WATCHDOG_RUNNING 77\n"))
        assertEquals(WatchdogResidency.Absent, HealWatchdogPlan.parseProbe("WATCHDOG_ABSENT\n"))
        assertEquals(WatchdogResidency.Unknown, HealWatchdogPlan.parseProbe(""))
        assertEquals(WatchdogResidency.Unknown, HealWatchdogPlan.parseProbe("WATCHDOG_RUNNING"))
        assertEquals(WatchdogResidency.Unknown, HealWatchdogPlan.parseProbe("WATCHDOG_RUNNING 0"))
        assertEquals(WatchdogResidency.Unknown, HealWatchdogPlan.parseProbe("noise"))
        val probe = HealWatchdogPlan.probeCommand()
        assertEquals(false, probe.contains("§"))
        // The probe is read-only: it never kills a legacy instance or starts anything.
        assertEquals(false, probe.contains("kill"))
        assertEquals(false, probe.contains("nohup"))
        assertEquals(true, probe.contains("cat ${HealWatchdogPlan.PID_FILE}"))
        assertEquals(true, probe.contains("matches ${HealWatchdogPlan.NAME}"))
        assertEquals(true, probe.contains("echo \"WATCHDOG_RUNNING \$p\""))
        assertEquals(true, probe.contains("echo ${HealWatchdogPlan.ABSENT_MARKER}"))
    }

    @Test fun watchdogEnsurePrefersTheShizukuSurface() {
        assertEquals(WatchdogSurface.SHIZUKU, HealWatchdogPlan.preferredSurface(true, true))
        assertEquals(WatchdogSurface.SHIZUKU, HealWatchdogPlan.preferredSurface(true, false))
        assertEquals(WatchdogSurface.CHANNEL, HealWatchdogPlan.preferredSurface(false, true))
        assertEquals(null, HealWatchdogPlan.preferredSurface(false, false))
    }

    @Test fun watchdogEnsureDeploysOnAbsenceAndDegradesWithoutASurface() {
        fun a(
            residency: WatchdogResidency,
            surface: Boolean = true,
            attemptThrottled: Boolean = false,
            degradedThrottled: Boolean = false,
        ) = HealWatchdogPlan.ensureAction(residency, surface, attemptThrottled, degradedThrottled)
        // Resident: nothing to do, whatever the surfaces.
        assertEquals(WatchdogEnsureAction.NONE, a(WatchdogResidency.Resident(5)))
        assertEquals(WatchdogEnsureAction.NONE, a(WatchdogResidency.Resident(5), surface = false))
        // Absent with a surface: deploy now; a throttled attempt waits for the next pass.
        assertEquals(WatchdogEnsureAction.DEPLOY, a(WatchdogResidency.Absent))
        assertEquals(WatchdogEnsureAction.NONE, a(WatchdogResidency.Absent, attemptThrottled = true))
        // Absent with no surface: a named degraded state, re-recorded at most per interval.
        assertEquals(WatchdogEnsureAction.DEGRADED_ABSENT, a(WatchdogResidency.Absent, surface = false))
        assertEquals(
            WatchdogEnsureAction.NONE,
            a(WatchdogResidency.Absent, surface = false, degradedThrottled = true),
        )
        // Unconfirmable residency behaves like absence, with its own degraded record.
        assertEquals(WatchdogEnsureAction.DEPLOY, a(WatchdogResidency.Unknown))
        assertEquals(WatchdogEnsureAction.NONE, a(WatchdogResidency.Unknown, attemptThrottled = true))
        assertEquals(WatchdogEnsureAction.DEGRADED_UNCONFIRMED, a(WatchdogResidency.Unknown, surface = false))
        assertEquals(
            WatchdogEnsureAction.NONE,
            a(WatchdogResidency.Unknown, surface = false, degradedThrottled = true),
        )
    }

    @Test fun shizukuHealRespectsAttemptLimits() {
        assertEquals(ShizukuHealPlan.NO_OP, ShizukuHealPlan.decide(false, false, true, 1, 299_000))
        assertEquals(ShizukuHealPlan.NO_OP, ShizukuHealPlan.decide(false, false, true, 4, 300_000))
        assertEquals(ShizukuHealPlan.START, ShizukuHealPlan.decide(false, false, true, 0, null))
        assertEquals(ShizukuHealPlan.START, ShizukuHealPlan.decide(false, false, true, 3, 300_000))
    }

    @Test fun shizukuAttemptsAtTheHourBoundaryExpire() {
        assertEquals(1, attemptsInLastHour(listOf(0L, 1L, 2L), nowMs = 3_600_001L))
    }

    @Test fun externalSelfRestartUsesTheH3GatesAndSharedHistory() {
        val now = 10 * SelfRestartPlan.DAY_MS
        fun d(
            alive: Boolean = false,
            heal: Boolean = false,
            runs: Int = 0,
            vd: Boolean = false,
            h: List<Long> = emptyList(),
            incident: SelfRestartIncident? = null,
        ) = ExternalSelfRestartPlan.decide(alive, heal, runs, vd, now, h, incident)
        assertEquals(ExternalSelfRestartPlan.GO, d())
        assertEquals(ExternalSelfRestartPlan.NOT_NEEDED, d(alive = true, runs = 3))
        assertEquals(ExternalSelfRestartPlan.HEAL_IN_FLIGHT, d(heal = true))
        assertEquals(SelfRestartDecision.SKIP_ACTIVE_RUNS.code, d(runs = 1))
        assertEquals(SelfRestartDecision.SKIP_VD_BUSY.code, d(vd = true))
        // An H-3 dispatch a minute ago (shared history) blocks the watchdog, and vice versa.
        val first = now - 600_000
        val incident = SelfRestartIncident(first).dispatched(first)
        assertEquals(SelfRestartDecision.SKIP_INTERVAL.code, d(incident = incident.dispatched(now - 60_000)))
        assertEquals(SelfRestartDecision.SKIP_INCIDENT_BUDGET.code, d(incident = incident.dispatched(now - 300_000)))
        assertEquals(SelfRestartDecision.SKIP_BUDGET.code, d(h = List(6) { now - (it + 1) * 3_600_000L }))
    }

    @Test fun watchdogOnlySubmitsRecoveryRequests() {
        val script = HealWatchdogPlan.script("ai.closepaw.mcpcredential")
        assertEquals(false, script.contains("§"))
        assertEquals(false, script.contains("kill"))
        assertEquals(false, script.contains("am force-stop"))
        // Item 5: the script now contains "app_process" as a count pattern (cp_server_pids), so
        // "never starts a server" is asserted on the start form's own markers instead.
        assertEquals(false, script.contains("/system/bin/app_process -"))
        assertEquals(false, script.contains("CLASSPATH="))
        assertEquals(false, script.contains(ShizukuServerForms.NICE_NAME_ARG))
        assertEquals(false, script.contains(ShizukuHealPlan.START_LOCK_FILE))
        assertEquals(false, Regex("&\\s*;").containsMatchIn(script))
        assertEquals(true, script.startsWith("{ flock -n 9 || exit 0;"))
        assertEquals(true, script.endsWith("} 9>>${HealWatchdogPlan.INSTANCE_LOCK_FILE}"))
        assertEquals(true, script.contains("ask absent"))
        assertEquals(true, script.contains("ask periodic"))
        assertEquals(true, script.contains("content call --uri content://ai.closepaw.mcpcredential --method selfRestart"))
        assertThrows(IllegalArgumentException::class.java) { HealWatchdogPlan.script("x; reboot") }
    }

    @Test fun watchdogLaunchIsSingleInstanceAndDetached() {
        val cmd = HealWatchdogPlan.launchCommand("sleep 1")
        assertEquals(true, cmd.contains("if matches ${HealWatchdogPlan.NAME}; then echo"))
        // All former names use the same replacement path.
        assertEquals(true, cmd.contains(
            "if matches closepaw-heal-watchdog-v1 || matches closepaw-heal-watchdog-v2 || " +
                "matches closepaw-heal-watchdog-v3 || matches closepaw-heal-watchdog-v4 || " +
                "matches closepaw-heal-watchdog-v5; then",
        ))
        assertEquals(true, cmd.contains("kill -TERM"))
        assertEquals(true, cmd.contains("timeout 21 sh -c 'flock 9'"))
        assertEquals(true, cmd.contains("( nohup setsid sh -c 'sleep 1' ${HealWatchdogPlan.NAME}"))
        assertEquals(true to 123, HealWatchdogPlan.parseLaunch("WATCHDOG_STARTED 123\n"))
        assertEquals(false to 456, HealWatchdogPlan.parseLaunch("WATCHDOG_RUNNING 456\n"))
        assertEquals(null, HealWatchdogPlan.parseLaunch("WATCHDOG_STARTED"))
        assertEquals(null, HealWatchdogPlan.parseLaunch("WATCHDOG_STARTED 0"))
    }

    @Test fun shellStartRequiresFreshPositiveAuthorizationInsideTheStartLock() {
        val authority = "ai.closepaw.mcpcredential"
        val command = ShizukuHealPlan.buildHealCommand(authority, "a".repeat(32))
        val authorization = HealWatchdogPlan.authorization(authority, HealWatchdogPlan.START_METHOD, "a".repeat(32))
        assertEquals(true, command.indexOf(ShizukuInventory.PROBE_COMMAND) in
            (command.indexOf("flock -n 8") + 1) until command.indexOf(authorization))
        assertEquals(true, command.indexOf(authorization) in 0 until command.indexOf(ShizukuHealPlan.EXTRACTED_START_COMMAND))
        assertEquals(true, authorization.contains("&& [ \"\$reply\" = 'Result: Bundle[{decision=go}]' ]"))
        assertEquals(true, authorization.contains("--arg ${"a".repeat(32)}"))
    }

    @Test fun selfRestartCommandStillWrapsTheSharedRestartScript() {
        val script = SelfRestartPlan.restartScript("ai.closepaw", AccessibilityServiceSetting.AGENT)
        val cmd = SelfRestartPlan.buildCommand("ai.closepaw", AccessibilityServiceSetting.AGENT)
        assertEquals(true, cmd.contains(SelfRestartPlan.shellQuote(script)))
    }

    @Test fun watchdogScriptEmitsWitnessLinesOnTheDecimatedCadence() {
        val script = HealWatchdogPlan.script("ai.closepaw.mcpcredential")
        // The witness line carries epoch, uptime, server pid:ticks, adbd pid and the
        // watchdog's own pid, appended to the same log under the same rotation (trim).
        assertEquals(true, script.contains("witness() {"))
        assertEquals(true, script.contains("pidof shizuku_server"))
        assertEquals(true, script.contains("pidof adbd"))
        assertEquals(true, script.contains("echo \"W \$we \${wup:-0} \${sp:-0}:\${st:-0} \${ap:-0} \$\$\" >> \"\$LOG\"; trim; };"))
        assertEquals(true, script.contains("w=\$((w+1)); if [ \"\$w\" -ge ${HealWatchdogPlan.WITNESS_EVERY_LOOPS} ]; then w=0; witness; fi;"))
        assertEquals(480, HealWatchdogPlan.WITNESS_EVERY_LOOPS * HealWatchdogPlan.LOOP_S)
        // The pre-existing log lines keep their exact shape; only rotation is factored out.
        assertEquals(true, script.contains("log() { echo \"\$(date +%s) watchdog_pid=\$\$ \$*\" >> \"\$LOG\"; trim; };"))
        assertEquals(false, script.contains("kill"))
        assertEquals(false, Regex("&\\s*;").containsMatchIn(script))
    }

    @Test fun witnessProbeParsesAllThreeIdentities() {
        val observation = IdentityWitnessPlan.parseProbe(
            "WITNESS srv=32085:179612345 wd=29803:179600001 adbd=29968",
        )
        assertEquals(
            WitnessObservation(
                WitnessObs.Seen(WitnessProcess(32085, 179612345)),
                WitnessObs.Seen(WitnessProcess(29803, 179600001)),
                WitnessObs.Seen(29968),
            ),
            observation,
        )
        // Noise around the marker line is tolerated.
        assertEquals(observation, IdentityWitnessPlan.parseProbe("junk\nWITNESS srv=32085:179612345 wd=29803:179600001 adbd=29968\n"))
    }

    @Test fun witnessProbeParsesAbsenceAndPartialReads() {
        assertEquals(
            WitnessObservation(WitnessObs.Absent, WitnessObs.Absent, WitnessObs.Absent),
            IdentityWitnessPlan.parseProbe("WITNESS srv=: wd=: adbd="),
        )
        // A pid whose ticks could not be read is unobserved, never a fabricated identity.
        assertEquals(
            WitnessObservation(
                WitnessObs.Unobserved,
                WitnessObs.Seen(WitnessProcess(19517, 42)),
                WitnessObs.Seen(1234),
            ),
            IdentityWitnessPlan.parseProbe("WITNESS srv=32085: wd=19517:42 adbd=1234"),
        )
        assertEquals(null, IdentityWitnessPlan.parseProbe("WITNESS srv=1:2 wd=3:4"))
        assertEquals(null, IdentityWitnessPlan.parseProbe("srv=1:2 wd=3:4 adbd=5"))
        assertEquals(null, IdentityWitnessPlan.parseProbe(""))
    }

    @Test fun witnessMergeEstablishesThenTracksTransitions() {
        val t0 = 1_796_089_515_000L // 2026-12-01 10:45:15 JST, the last witnessed binder-ready.
        val alive = WitnessObservation(
            WitnessObs.Seen(WitnessProcess(32085, 111_000)),
            WitnessObs.Seen(WitnessProcess(29803, 222_000)),
            WitnessObs.Seen(29968),
        )
        val (established, firstTransitions) = IdentityWitnessPlan.merge(WitnessRecord(), alive, t0)
        assertEquals(alive.server, established.server)
        assertEquals(alive.watchdog, established.watchdog)
        assertEquals(alive.adbd, established.adbd)
        assertEquals(t0, established.observedAtMs)
        // First observation of each field is a transition out of unobserved.
        assertEquals(listOf("server", "watchdog", "adbd"), firstTransitions.map { it.field })
        assertTrue(firstTransitions.all { it.from is WitnessObs.Unobserved })

        val (steady, noTransitions) = IdentityWitnessPlan.merge(established, alive, t0 + 30_000)
        assertEquals(established.copy(observedAtMs = t0 + 30_000), steady)
        assertEquals(emptyList<WitnessTransition>(), noTransitions)

        // The 2026-12-01 pattern: server and watchdog vanish together, adbd survives.
        val died = alive.copy(server = WitnessObs.Absent, watchdog = WitnessObs.Absent)
        val (afterDeath, deathTransitions) = IdentityWitnessPlan.merge(steady, died, t0 + 300_000)
        assertEquals(listOf("server", "watchdog"), deathTransitions.map { it.field })
        assertEquals(WitnessObs.Seen(29968), afterDeath.adbd)

        // adbd restarting inside a window is its own transition.
        val adbdRestarted = died.copy(adbd = WitnessObs.Seen(30111))
        val (_, adbdTransitions) = IdentityWitnessPlan.merge(afterDeath, adbdRestarted, t0 + 330_000)
        assertEquals(listOf("adbd"), adbdTransitions.map { it.field })
        assertEquals(WitnessObs.Seen(29968), adbdTransitions.single().from)
        assertEquals(WitnessObs.Seen(30111), adbdTransitions.single().to)

        // Pid reuse (same pid, new start ticks) is a change of identity, not a match.
        val reused = died.copy(server = WitnessObs.Seen(WitnessProcess(32085, 999_000)))
        val (_, reuseTransitions) = IdentityWitnessPlan.merge(afterDeath, reused, t0 + 360_000)
        assertEquals(listOf("server"), reuseTransitions.map { it.field })
    }

    @Test fun witnessMergeNeverLetsABlindPassOverwrite() {
        val t0 = 1_796_089_515_000L
        val alive = WitnessObservation(
            WitnessObs.Seen(WitnessProcess(32085, 111_000)),
            WitnessObs.Seen(WitnessProcess(29803, 222_000)),
            WitnessObs.Seen(29968),
        )
        val (established, _) = IdentityWitnessPlan.merge(WitnessRecord(), alive, t0)
        val (afterBlind, transitions) = IdentityWitnessPlan.merge(
            established, WitnessObservation.UNOBSERVED, t0 + 30_000,
        )
        assertEquals(established, afterBlind)
        assertEquals(emptyList<WitnessTransition>(), transitions)
        // A partially blind pass updates only the fields it actually observed.
        val partial = WitnessObservation(WitnessObs.Unobserved, WitnessObs.Absent, WitnessObs.Unobserved)
        val (afterPartial, partialTransitions) = IdentityWitnessPlan.merge(established, partial, t0 + 60_000)
        assertEquals(alive.server, afterPartial.server)
        assertEquals(WitnessObs.Absent, afterPartial.watchdog)
        assertEquals(listOf("watchdog"), partialTransitions.map { it.field })
    }

    /** Review D6: an unobserved-server pass never advances the stored adbd past a Seen server. */
    @Test fun witnessMergeHoldsAdbdWhileTheSeenServerIsUnobserved() {
        val t0 = 1_796_089_515_000L
        val oldAdbd = WitnessProcess(29968, 100_000)
        val newAdbd = WitnessProcess(30111, 400_000)
        val server = WitnessProcess(32085, 111_000, "S", "0::/system/uid_0/pid_29968")
        val alive = WitnessObservation(
            WitnessObs.Seen(server), WitnessObs.Absent, WitnessObs.Seen(29968), WitnessObs.Seen(oldAdbd),
        )
        val (established, _) = IdentityWitnessPlan.merge(WitnessRecord(), alive, t0)
        assertEquals(WitnessObs.Seen(oldAdbd), established.adbdIdentity)

        // srv=? but a new adbd: both adbd fields are held, with no adbd transition.
        val blindServer = WitnessObservation(
            WitnessObs.Unobserved, WitnessObs.Absent, WitnessObs.Seen(30111), WitnessObs.Seen(newAdbd),
        )
        val (held, heldTransitions) = IdentityWitnessPlan.merge(established, blindServer, t0 + 30_000)
        assertEquals(WitnessObs.Seen(oldAdbd), held.adbdIdentity)
        assertEquals(WitnessObs.Seen(29968), held.adbd)
        assertEquals(WitnessObs.Seen(server), held.server)
        assertFalse(heldTransitions.any { it.field == "adbd" })

        // The next pass sees the death: classification (McpMaintenance uses the stored record's
        // adbdIdentity as "before") still compares against the pre-death adbd → CO_DEATH.
        val died = blindServer.copy(server = WitnessObs.Absent)
        val before = (held.adbdIdentity as WitnessObs.Seen<WitnessProcess>).value
        fun classify(adbdBefore: WitnessProcess) = CoDeathPolicy.classify(
            CoDeathInput(server, adbdBefore, died.adbdIdentity, null, 4_010_000, t0 + 60_000, 4_020_000),
        )
        assertEquals(ShizukuDeathClass.CO_DEATH, classify(before).deathClass)
        // What the pre-fix merge would have produced: the post-death adbd as "before" → ORDINARY.
        assertEquals(ShizukuDeathClass.ORDINARY, classify(newAdbd).deathClass)
        val (afterDeath, deathTransitions) = IdentityWitnessPlan.merge(held, died, t0 + 60_000)
        assertEquals(WitnessObs.Seen(newAdbd), afterDeath.adbdIdentity)
        assertTrue(deathTransitions.any { it.field == "adbd" })

        // With no stored Seen server there is nothing to protect: adbd advances as before.
        val (noServer, _) = IdentityWitnessPlan.merge(
            established.copy(server = WitnessObs.Absent), blindServer, t0 + 90_000,
        )
        assertEquals(WitnessObs.Seen(newAdbd), noServer.adbdIdentity)
    }

    @Test fun witnessRecordRoundTripsThroughJson() {
        val record = WitnessRecord(
            server = WitnessObs.Seen(WitnessProcess(16287, 555_000)),
            watchdog = WitnessObs.Absent,
            adbd = WitnessObs.Seen(29968),
            observedAtMs = 1_796_093_130_000L,
        )
        assertEquals(record, IdentityWitnessPlan.decodeRecord(IdentityWitnessPlan.encodeRecord(record)))
        assertEquals(WitnessRecord(), IdentityWitnessPlan.decodeRecord(IdentityWitnessPlan.encodeRecord(WitnessRecord())))
        assertEquals(null, IdentityWitnessPlan.decodeRecord(null))
        assertEquals(null, IdentityWitnessPlan.decodeRecord(""))
        assertEquals(null, IdentityWitnessPlan.decodeRecord("not json"))
        assertEquals(null, IdentityWitnessPlan.decodeRecord("[1,2,3]"))
        // One malformed field degrades alone; the rest of the record survives.
        val degraded = IdentityWitnessPlan.decodeRecord(
            """{"server":{"state":"seen","value":{"pid":"x","startTicks":1}},"watchdog":{"state":"absent"},"adbd":{"state":"seen","value":{"pid":7}},"observedAtMs":9}""",
        )
        assertEquals(WitnessObs.Unobserved, degraded?.server)
        assertEquals(WitnessObs.Absent, degraded?.watchdog)
        assertEquals(WitnessObs.Seen(7), degraded?.adbd)
        assertEquals(9L, degraded?.observedAtMs)
    }

    @Test fun witnessTransitionLineCarriesJstTimeAndBothStates() {
        val transition = WitnessTransition(
            IdentityWitnessPlan.FIELD_SERVER,
            WitnessObs.Seen(WitnessProcess(32085, 111_000)),
            WitnessObs.Absent,
        )
        val line = IdentityWitnessPlan.transitionLine(transition, 1_796_089_515_000L)
        assertTrue(line.contains("\"at\":\"2026-12-01T10:45:15+09:00\""))
        assertTrue(line.contains("\"atMs\":1796089515000"))
        assertTrue(line.contains("\"field\":\"server\""))
        assertTrue(line.contains("\"from\":{\"pid\":32085,\"startTicks\":111000}"))
        assertTrue(line.contains("\"to\":null"))
        val firstSeen = IdentityWitnessPlan.transitionLine(
            WitnessTransition(IdentityWitnessPlan.FIELD_ADBD, WitnessObs.Unobserved, WitnessObs.Seen(29968)),
            1_796_089_515_000L,
        )
        assertTrue(firstSeen.contains("\"from\":\"unobserved\""))
        assertTrue(firstSeen.contains("\"to\":{\"pid\":29968}"))
    }

    // ---- Death witness W-3 (bundle B) ----

    private val deathT0 = 1_796_089_515_000L // 2026-12-01 10:45:15 JST.

    @Test fun deathRingEventRoundTripsThroughJsonl() {
        val event = DeathRingEvent(
            atMs = deathT0,
            uptimeS = 123_456,
            kind = DeathWitnessPlan.KIND_SETTING_ADB_WIFI,
            detail = "1->0",
        )
        val line = DeathWitnessPlan.encodeEvent(event)
        assertTrue(line.contains("\"at\":\"2026-12-01T10:45:15+09:00\""))
        assertEquals(event, DeathWitnessPlan.decodeEvent(line))
        val decoded = DeathWitnessPlan.decodeEvents("$line\nnot json\n\n$line")
        assertEquals(listOf(event, event), decoded)
        assertEquals(null, DeathWitnessPlan.decodeEvent("{\"kind\":\"x\"}"))
        assertEquals(null, DeathWitnessPlan.decodeEvent(""))
    }

    @Test fun deathRingTrimKeepsNewestLinesWithinTheKeepBound() {
        val line = "x".repeat(99) + "\n" // 100 bytes per line.
        val bytes = line.repeat(2_000).toByteArray(Charsets.UTF_8) // 200_000 bytes > 128 KiB max.
        val trimmed = DeathWitnessPlan.trimmedBytes(bytes)
        // Aligned forward to a line boundary: 65_500 of the newest bytes survive as
        // 655 whole lines, never a partial first line.
        assertEquals(65_500, trimmed.size)
        assertEquals(
            655,
            String(trimmed, Charsets.UTF_8).lineSequence().count { it.isNotEmpty() },
        )
        val small = "abc\n".toByteArray(Charsets.UTF_8)
        assertTrue(small.contentEquals(DeathWitnessPlan.trimmedBytes(small)))
    }

    @Test fun deathSnapshotAssemblyFiltersRingTailToTheDeathWindow() {
        val record = WitnessRecord(
            server = WitnessObs.Seen(WitnessProcess(32085, 111_000)),
            watchdog = WitnessObs.Seen(WitnessProcess(29803, 222_000)),
            adbd = WitnessObs.Seen(29968),
            observedAtMs = deathT0 - 30_000,
        )
        fun event(atMs: Long, kind: String) = DeathRingEvent(atMs, 0, kind, "")
        val ring = listOf(
            event(deathT0 - DeathWitnessPlan.RING_TAIL_WINDOW_MS - 1, "too_old"),
            event(deathT0 - DeathWitnessPlan.RING_TAIL_WINDOW_MS, "window_edge"),
            event(deathT0 - 60_000, DeathWitnessPlan.KIND_WIFI_LOST),
            event(deathT0, DeathWitnessPlan.KIND_BINDER_DEAD),
            event(deathT0 + 1_000, "after_death"),
        )
        val snapshot = DeathWitnessPlan.assemble(
            detectedAtMs = deathT0,
            detectedUptimeS = 999,
            lastSeen = record,
            settings = DeathSettings(adbWifiEnabled = "1", adbEnabled = "1"),
            wifi = DeathWifiState(connected = false, transport = null, ssid = null, validated = null),
            ring = ring,
        )
        assertEquals(
            listOf("window_edge", DeathWitnessPlan.KIND_WIFI_LOST, DeathWitnessPlan.KIND_BINDER_DEAD),
            snapshot.ringTail.map { it.kind },
        )
        assertEquals(WitnessObs.Seen(WitnessProcess(32085, 111_000)), snapshot.lastServer)
        assertEquals(WitnessObs.Seen(29968), snapshot.lastAdbd)
        assertTrue(snapshot.pendingHarvest)
        assertEquals(null, snapshot.harvest)

        // The 100-event cap keeps the newest events.
        val many = (0 until 150).map { event(deathT0 - 150_000 + it * 1_000L, "e$it") }
        val capped = DeathWitnessPlan.ringTail(many, deathT0)
        assertEquals(DeathWitnessPlan.RING_TAIL_MAX_EVENTS, capped.size)
        assertEquals("e149", capped.last().kind)
    }

    @Test fun deathSnapshotRoundTripsThroughJson() {
        val snapshot = DeathWitnessPlan.assemble(
            detectedAtMs = deathT0,
            detectedUptimeS = 42,
            lastSeen = WitnessRecord(
                server = WitnessObs.Seen(WitnessProcess(1, 2)),
                watchdog = WitnessObs.Absent,
                adbd = WitnessObs.Unobserved,
            ),
            settings = DeathSettings(adbWifiEnabled = "0", adbEnabled = null),
            wifi = DeathWifiState(connected = true, transport = "wifi", ssid = "home", validated = true),
            ring = listOf(DeathRingEvent(deathT0 - 1_000, 41, DeathWitnessPlan.KIND_WIFI_LOST, "transport=wifi")),
        )
        assertEquals(snapshot, DeathWitnessPlan.decodeSnapshot(DeathWitnessPlan.encodeSnapshot(snapshot)))
        val harvest = DeathHarvest(
            harvestedAtMs = deathT0 + 60_000,
            logcatLines = listOf("12-01 10:44:00.000  1000  1000 I adbd: restarting"),
            server = WitnessObs.Seen(WitnessProcess(33000, 333_000)),
            adbd = WitnessObs.Seen(WitnessProcess(30111, 444_000)),
            serverCgroup = "0::/system/uid_0/pid_30111",
            adbdCgroup = "0::/system/uid_0/pid_30111",
            wifiRecLines = listOf("rec[0]: time=12-01 10:44:00 processed=Disconnect"),
        )
        val completed = DeathWitnessPlan.completeHarvest(snapshot, harvest)
        assertFalse(completed.pendingHarvest)
        assertEquals(completed, DeathWitnessPlan.decodeSnapshot(DeathWitnessPlan.encodeSnapshot(completed)))
        assertEquals(null, DeathWitnessPlan.decodeSnapshot("not json"))
        assertEquals(null, DeathWitnessPlan.decodeSnapshot(null))
    }

    @Test fun deathHarvestRequiresBothTimestampsToDefer() {
        assertTrue(DeathWitnessPlan.harvestDue(deathT0, null, null, deathT0))
        assertTrue(DeathWitnessPlan.harvestDue(deathT0, null, deathT0, deathT0))
        assertTrue(DeathWitnessPlan.harvestDue(deathT0, deathT0, null, deathT0))
    }

    @Test fun deathHarvestDefersUntilCooldownExpiresUnlessIncidentIsNew() {
        val lastHarvest = deathT0 + 60_000L
        fun due(elapsed: Long, deathOffset: Long) = DeathWitnessPlan.harvestDue(
            lastHarvest + elapsed, lastHarvest, deathT0, deathT0 + deathOffset,
        )
        assertFalse(due(599_999L, 1_000L))
        assertFalse(due(599_999L, 600_000L))
        assertTrue(due(599_999L, 600_001L))
        assertTrue(due(600_000L, 1_000L))
    }

    @Test fun deathLogcatSpoolKeepsFiveMinuteFloor() {
        val spool = DeathWitnessPlan.buildLogcatSpoolCommand(deathT0, zone = java.time.ZoneId.of("Asia/Tokyo"))
        assertTrue(spool.contains("-v epoch -T \"12-01 10:40:15.000\""))
    }

    @Test fun deathHarvestCommandAndParserCoverAllSections() {
        val command = DeathWitnessPlan.buildHarvestCommand(deathT0)
        assertTrue(command.contains("logcat -d -v threadtime -T \"12-01 10:42:15.000\""))
        assertTrue(command.contains("dumpsys wifi"))
        assertTrue(command.contains("grep '^0::'"))

        val output = """
            ===DEATH_LOGCAT===
            12-01 10:44:00.000  1000  1000 I adbd: restarting in TCP mode
            12-01 10:44:01.000  2000  2000 I ShizukuServer: starting
            ===DEATH_IDENT===
            srv=33000:333000 cg=0::/system/uid_0/pid_30111
            adbd=30111:444000 cg=0::/system/uid_0/pid_30111
            ===DEATH_WIFI===
            rec[0]: time=12-01 09:00:00 processed=OldEvent
            rec[1]: time=12-01 10:44:30 processed=Disconnect
            rec[2]: time=12-01 10:59:59 processed=Reconnect
            rec[3]: no timestamp here
        """.trimIndent()
        val harvest = DeathWitnessPlan.parseHarvest(output, deathT0, deathT0 + 120_000)
        assertEquals(
            DeathHarvest(
                harvestedAtMs = deathT0 + 120_000,
                logcatLines = listOf(
                    "12-01 10:44:00.000  1000  1000 I adbd: restarting in TCP mode",
                    "12-01 10:44:01.000  2000  2000 I ShizukuServer: starting",
                ),
                server = WitnessObs.Seen(WitnessProcess(33000, 333_000)),
                adbd = WitnessObs.Seen(WitnessProcess(30111, 444_000)),
                serverCgroup = "0::/system/uid_0/pid_30111",
                adbdCgroup = "0::/system/uid_0/pid_30111",
                // 09:00 is outside death ±15 min; the unstamped line is kept, bounded.
                wifiRecLines = listOf(
                    "rec[1]: time=12-01 10:44:30 processed=Disconnect",
                    "rec[2]: time=12-01 10:59:59 processed=Reconnect",
                    "rec[3]: no timestamp here",
                ),
            ),
            harvest,
        )
        // Absent processes parse as absent, not as fabricated identities.
        val absent = DeathWitnessPlan.parseHarvest(
            "===DEATH_IDENT===\nsrv=: cg=\nadbd=: cg=\n===DEATH_WIFI===\n",
            deathT0, deathT0,
        )
        assertEquals(WitnessObs.Absent, absent?.server)
        assertEquals(WitnessObs.Absent, absent?.adbd)
        assertEquals(null, absent?.serverCgroup)
        assertEquals(null, DeathWitnessPlan.parseHarvest("no sections at all", deathT0, deathT0))
    }

    private fun retained(stamp: Long, protected: Boolean) =
        DeathRetentionEntry(DeathWitnessPlan.snapshotFileName(stamp), stamp, protected)

    @Test fun deathSnapshotRetentionKeepsTheNewestThreeWhenNothingIsProtected() {
        val entries = listOf(1000L, 4000L, 2000L, 5000L, 3000L).map { retained(it, protected = false) }
        assertEquals(
            listOf("snapshot-1000.json", "snapshot-2000.json"),
            DeathWitnessPlan.snapshotsToDelete(entries),
        )
        assertEquals(emptyList<String>(), DeathWitnessPlan.snapshotsToDelete(entries.take(3)))
        assertEquals("snapshot-1796089515000.json", DeathWitnessPlan.snapshotFileName(deathT0))
        assertEquals(deathT0, DeathWitnessPlan.parseSnapshotFileName("snapshot-1796089515000.json"))
        assertEquals(null, DeathWitnessPlan.parseSnapshotFileName("events.jsonl"))
        assertEquals(null, DeathWitnessPlan.parseSnapshotFileName("snapshot-x.json"))
    }

    /** The W-3 retention invariant (2026-12-04): insurance captures never evict an uncollected death. */
    @Test fun insuranceSnapshotsCannotEvictAnUncollectedDeath() {
        // The oldest file is a real death still awaiting collection; three newer insurance
        // captures arrive (Shizuku stays down, one every ring window).
        val death = retained(1000L, protected = true)
        val insurance = listOf(2000L, 3000L, 4000L).map { retained(it, protected = false) }
        val deleted = DeathWitnessPlan.snapshotsToDelete(listOf(death) + insurance)
        assertEquals(listOf("snapshot-2000.json"), deleted)
        assertFalse(death.fileName in deleted)
        // Keep going: with every slot but the death's taken by insurance, each new
        // insurance capture evicts insurance, never the death.
        var stored = listOf(death) + insurance.drop(1)
        for (stamp in 5000L..9000L step 1000L) {
            stored = stored + retained(stamp, protected = false)
            val gone = DeathWitnessPlan.snapshotsToDelete(stored)
            assertFalse(death.fileName in gone)
            stored = stored.filterNot { it.fileName in gone }
            assertEquals(DeathWitnessPlan.SNAPSHOTS_KEPT, stored.size)
        }
        assertTrue(stored.contains(death))
    }

    @Test fun anInsuranceCaptureAtTheCapDeletesItselfRatherThanADeath() {
        val deaths = listOf(1000L, 2000L, 3000L).map { retained(it, protected = true) }
        val insurance = retained(4000L, protected = false)
        assertEquals(listOf(insurance.fileName), DeathWitnessPlan.snapshotsToDelete(deaths + insurance))
    }

    @Test fun onlyDeathsBeyondTheCapEvictTheOldestDeath() {
        val deaths = listOf(1000L, 2000L, 3000L, 4000L).map { retained(it, protected = true) }
        assertEquals(listOf("snapshot-1000.json"), DeathWitnessPlan.snapshotsToDelete(deaths))
    }

    @Test fun awaitingCollectionMeansAnUnstagedBinderDeath() {
        val base = DeathWitnessPlan.assemble(
            detectedAtMs = deathT0, detectedUptimeS = 1,
            lastSeen = WitnessRecord(WitnessObs.Absent, WitnessObs.Absent, WitnessObs.Absent),
            settings = DeathSettings(null, null),
            wifi = DeathWifiState(false, null, null, null),
            ring = emptyList(),
        )
        assertEquals(DeathTrigger.BINDER_DEAD, base.trigger)
        assertTrue(DeathWitnessPlan.awaitingCollection(base))
        assertFalse(DeathWitnessPlan.awaitingCollection(base.copy(trigger = DeathTrigger.INSURANCE)))
        assertFalse(DeathWitnessPlan.awaitingCollection(base.copy(stagedAtMs = deathT0 + 1)))
        // Harvested but not staged: still protected, and queued for a stage retry.
        val harvestedUnstaged = base.copy(pendingHarvest = false)
        assertTrue(DeathWitnessPlan.awaitingCollection(harvestedUnstaged))
        assertTrue(DeathWitnessPlan.awaitingStage(harvestedUnstaged))
        assertFalse(DeathWitnessPlan.awaitingStage(base))
        assertFalse(DeathWitnessPlan.awaitingStage(harvestedUnstaged.copy(stagedAtMs = deathT0 + 1)))
    }

    @Test fun triggerAndStageRoundTripAndLegacyFilesReadAsDeaths() {
        val snapshot = DeathWitnessPlan.assemble(
            detectedAtMs = deathT0, detectedUptimeS = 1,
            lastSeen = WitnessRecord(WitnessObs.Absent, WitnessObs.Absent, WitnessObs.Absent),
            settings = DeathSettings(null, null),
            wifi = DeathWifiState(false, null, null, null),
            ring = emptyList(),
            trigger = DeathTrigger.INSURANCE,
        ).copy(stagedAtMs = deathT0 + 5)
        assertEquals(snapshot, DeathWitnessPlan.decodeSnapshot(DeathWitnessPlan.encodeSnapshot(snapshot)))
        // A file written before triggers existed has neither field: fail-safe, a real uncollected death.
        val legacy = DeathWitnessPlan.decodeSnapshot("""{"detectedAtMs":$deathT0,"pendingHarvest":false}""")
        assertEquals(DeathTrigger.BINDER_DEAD, legacy?.trigger)
        assertEquals(null, legacy?.stagedAtMs)
        assertTrue(DeathWitnessPlan.awaitingCollection(checkNotNull(legacy)))
    }

    /** Review 2026-12-04: a stale save from the recovery pass must not undo a listener upgrade. */
    @Test fun concurrentSavesNeverDowngradeADeathOrRevertAHarvest() {
        val insurance = DeathWitnessPlan.assemble(
            detectedAtMs = deathT0, detectedUptimeS = 1,
            lastSeen = WitnessRecord(WitnessObs.Absent, WitnessObs.Absent, WitnessObs.Absent),
            settings = DeathSettings(null, null),
            wifi = DeathWifiState(false, null, null, null),
            ring = emptyList(),
            trigger = DeathTrigger.INSURANCE,
        )
        val harvest = DeathHarvest(
            harvestedAtMs = deathT0 + 60_000, logcatLines = listOf("l"),
            server = WitnessObs.Absent, adbd = WitnessObs.Absent,
            serverCgroup = null, adbdCgroup = null, wifiRecLines = emptyList(),
        )
        // The pass read the insurance copy, harvested it; meanwhile the listener upgraded the file.
        val upgradedOnDisk = insurance.copy(trigger = DeathTrigger.BINDER_DEAD)
        val staleHarvestSave = DeathWitnessPlan.completeHarvest(insurance, harvest)
        val merged = DeathWitnessPlan.mergeSnapshot(upgradedOnDisk, staleHarvestSave)
        assertEquals(DeathTrigger.BINDER_DEAD, merged.trigger)
        assertEquals(harvest, merged.harvest)
        assertFalse(merged.pendingHarvest)
        assertTrue(DeathWitnessPlan.awaitingCollection(merged))
        // The pass then staged its (insurance) copy: the stage mark must not stick to the death.
        val staleStageSave = staleHarvestSave.copy(stagedAtMs = deathT0 + 61_000)
        val afterStage = DeathWitnessPlan.mergeSnapshot(merged, staleStageSave)
        assertEquals(DeathTrigger.BINDER_DEAD, afterStage.trigger)
        assertEquals(null, afterStage.stagedAtMs)
        assertTrue(DeathWitnessPlan.awaitingStage(afterStage))
        // Reverse order: the upgrade is saved from a stale pending copy over a harvested file.
        val harvestedOnDisk = staleHarvestSave
        val staleUpgrade = insurance.copy(trigger = DeathTrigger.BINDER_DEAD)
        val merged2 = DeathWitnessPlan.mergeSnapshot(harvestedOnDisk, staleUpgrade)
        assertEquals(DeathTrigger.BINDER_DEAD, merged2.trigger)
        assertEquals(harvest, merged2.harvest)
        assertFalse(merged2.pendingHarvest)
        // Same trigger: a later stage mark is kept; a different death is never merged.
        val stagedDeath = merged2.copy(stagedAtMs = deathT0 + 70_000)
        assertEquals(deathT0 + 70_000, DeathWitnessPlan.mergeSnapshot(stagedDeath, merged2).stagedAtMs)
        val other = staleUpgrade.copy(detectedAtMs = deathT0 + 1)
        assertEquals(other, DeathWitnessPlan.mergeSnapshot(stagedDeath, other))
    }

    @Test fun captureDedupeUpgradesInsuranceToADeathButNeverTheReverse() {
        val insurance = DeathWitnessPlan.assemble(
            detectedAtMs = deathT0, detectedUptimeS = 1,
            lastSeen = WitnessRecord(WitnessObs.Absent, WitnessObs.Absent, WitnessObs.Absent),
            settings = DeathSettings(null, null),
            wifi = DeathWifiState(false, null, null, null),
            ring = emptyList(),
            trigger = DeathTrigger.INSURANCE,
        )
        val window = 180_000L
        assertEquals(DeathCaptureAction.CAPTURE, DeathWitnessPlan.captureAction(null, deathT0, DeathTrigger.INSURANCE, window))
        assertEquals(DeathCaptureAction.UPGRADE_TO_DEATH,
            DeathWitnessPlan.captureAction(insurance, deathT0 + 1_000, DeathTrigger.BINDER_DEAD, window))
        assertEquals(DeathCaptureAction.SKIP,
            DeathWitnessPlan.captureAction(insurance, deathT0 + 1_000, DeathTrigger.INSURANCE, window))
        val death = insurance.copy(trigger = DeathTrigger.BINDER_DEAD)
        assertEquals(DeathCaptureAction.SKIP,
            DeathWitnessPlan.captureAction(death, deathT0 + 1_000, DeathTrigger.INSURANCE, window))
        assertEquals(DeathCaptureAction.SKIP,
            DeathWitnessPlan.captureAction(death, deathT0 + 1_000, DeathTrigger.BINDER_DEAD, window))
        assertEquals(DeathCaptureAction.CAPTURE,
            DeathWitnessPlan.captureAction(death, deathT0 + window, DeathTrigger.BINDER_DEAD, window))
    }

    @Test fun deathStageCommandDecodesBase64IntoTheStageDir() {
        val command = DeathWitnessPlan.buildStageCommand("eyJhIjoxfQ==", deathT0)
        assertEquals(
            "mkdir -p /data/local/tmp/closepaw-death-witness && " +
                "printf %s 'eyJhIjoxfQ==' | base64 -d > " +
                "/data/local/tmp/closepaw-death-witness/snapshot-1796089515000.json.tmp && " +
                "mv -f /data/local/tmp/closepaw-death-witness/snapshot-1796089515000.json.tmp " +
                "/data/local/tmp/closepaw-death-witness/snapshot-1796089515000.json",
            command,
        )
        assertThrows(IllegalArgumentException::class.java) {
            DeathWitnessPlan.buildStageCommand("bad;rm -rf", deathT0)
        }
    }
}
