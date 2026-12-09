package ai.closepaw.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoDeathPolicyTest {
    // CLK_TCK 100: 900_000 ticks = 9_000 s of uptime.
    private val oldAdbd = WitnessProcess(25359, 800_000, "S", "0::/system/uid_0/pid_25359")
    private val server = WitnessProcess(25400, 900_000, "S", "0::/system/uid_0/pid_25359")
    private val newAdbd = WitnessProcess(29001, 1_500_000, "S", "0::/system/uid_0/pid_29001")
    private val wall = 1_765_184_780_000L

    private fun input(
        lastServer: WitnessProcess = server,
        before: WitnessProcess? = oldAdbd,
        after: WitnessObs<WitnessProcess> = WitnessObs.Seen(newAdbd),
        aliveUptime: Long? = 14_990_000,
        detectedUptime: Long = 15_000_000,
        nowUptime: Long = 15_060_000,
        clkTck: Long = 100,
    ) = CoDeathInput(lastServer, before, after, aliveUptime, detectedUptime, wall, nowUptime, clkTck)

    private fun adbdStartingAtMs(ms: Long) = WitnessProcess(29001, ms / 10, "S", null)

    @Test fun the20261208ShapeIsACoDeathByCgroupOwner() {
        val e = CoDeathPolicy.classify(input())
        assertEquals(ShizukuDeathClass.CO_DEATH, e.deathClass)
        assertEquals("cgroup_owner_adbd_replaced", e.reason)
        assertEquals(25359, e.cgroupOwnerPid)
        assertEquals("25359:800000", e.adbdBefore)
        assertEquals("29001:1500000", e.adbdAfter)
        assertEquals("29001:1500000", e.adbdEpoch)
        assertEquals(15_000_000L, e.adbdAfterStartUptimeMs)
        assertTrue(e.final)
    }

    @Test fun cgroupEvidenceHoldsEvenWhenTheDeathWindowIsUnknown() {
        // Surfaces were down for an hour: timing says nothing, the cgroup still does.
        val late = WitnessProcess(29001, 1_800_000)
        val e = CoDeathPolicy.classify(input(after = WitnessObs.Seen(late), aliveUptime = null, nowUptime = 18_100_000))
        assertEquals(ShizukuDeathClass.CO_DEATH, e.deathClass)
        assertNull(e.windowStartUptimeMs)
    }

    @Test fun adbdPidReuseWithNewStartTicksIsStillARestart() {
        val reused = WitnessProcess(25359, 1_500_000)
        val e = CoDeathPolicy.classify(input(after = WitnessObs.Seen(reused)))
        assertEquals(ShizukuDeathClass.CO_DEATH, e.deathClass)
        assertEquals("25359:1500000", e.adbdEpoch)
    }

    @Test fun timingAloneClassifiesACoDeathWithoutCgroup() {
        val noCgroup = server.copy(cgroup = null)
        val e = CoDeathPolicy.classify(input(lastServer = noCgroup))
        assertEquals(ShizukuDeathClass.CO_DEATH, e.deathClass)
        assertEquals("adbd_restart_in_window", e.reason)
        // Unknown previous adbd: an adbd younger than the server that started in the window.
        assertEquals("adbd_restart_in_window", CoDeathPolicy.classify(input(before = null)).reason)
    }

    @Test fun ordinaryWhenAdbdIsObservedUnchanged() {
        val e = CoDeathPolicy.classify(input(after = WitnessObs.Seen(oldAdbd.copy(state = "R"))))
        assertEquals(ShizukuDeathClass.ORDINARY, e.deathClass)
        assertEquals("adbd_unchanged", e.reason)
        assertNull(e.adbdEpoch)
        assertTrue(e.final)
    }

    @Test fun ordinaryWhenTheCurrentAdbdPredatesTheServer() {
        val e = CoDeathPolicy.classify(input(before = null, after = WitnessObs.Seen(oldAdbd)))
        assertEquals(ShizukuDeathClass.ORDINARY, e.deathClass)
        assertEquals("adbd_predates_server", e.reason)
        // A different stored adbd that also predates the server is contradictory.
        val other = WitnessProcess(24000, 700_000)
        assertEquals("adbd_inconsistent",
            CoDeathPolicy.classify(input(before = other, after = WitnessObs.Seen(oldAdbd))).reason)
    }

    @Test fun unknownWhileAdbdIsUnobservedAndReclassifiedLater() {
        val e = CoDeathPolicy.classify(input(after = WitnessObs.Unobserved))
        assertEquals(ShizukuDeathClass.UNKNOWN, e.deathClass)
        assertEquals("adbd_unobserved", e.reason)
        assertEquals("unobserved", e.adbdAfter)
        assertFalse(e.final)
        assertTrue(CoDeathPolicy.shouldReclassify(e, 15_000_000))
        assertTrue(CoDeathPolicy.shouldReclassify(e, 15_000_000 + CoDeathPolicy.RECLASSIFY_WINDOW_MS - 1))
        assertFalse(CoDeathPolicy.shouldReclassify(e, 15_000_000 + CoDeathPolicy.RECLASSIFY_WINDOW_MS))
        // An uptime from before detection means a new boot: never reclassify.
        assertFalse(CoDeathPolicy.shouldReclassify(e, 14_000_000))
        assertFalse(CoDeathPolicy.shouldReclassify(CoDeathPolicy.classify(input()), 15_000_000))
    }

    @Test fun aProvisionalRecordSharpensOnceAdbdIsSeen() {
        val provisional = CoDeathPolicy.classify(input(after = WitnessObs.Unobserved))
        // Still unobserved: unchanged record.
        assertEquals(provisional, CoDeathPolicy.reclassify(provisional, WitnessObs.Unobserved, 15_090_000))
        val sharpened = CoDeathPolicy.reclassify(provisional, WitnessObs.Seen(newAdbd), 15_090_000)
        assertEquals(ShizukuDeathClass.CO_DEATH, sharpened.deathClass)
        assertEquals("cgroup_owner_adbd_replaced", sharpened.reason)
        assertEquals(provisional.deathDetectedAtWallMs, sharpened.deathDetectedAtWallMs)
        assertEquals(provisional.windowStartUptimeMs, sharpened.windowStartUptimeMs)
        assertEquals(ShizukuDeathClass.ORDINARY,
            CoDeathPolicy.reclassify(provisional, WitnessObs.Seen(oldAdbd), 15_090_000).deathClass)
        // Past the window the provisional UNKNOWN is frozen (it keeps consuming the F2 budget).
        val late = 15_000_000 + CoDeathPolicy.RECLASSIFY_WINDOW_MS
        assertEquals(provisional, CoDeathPolicy.reclassify(provisional, WitnessObs.Seen(newAdbd), late))
        assertEquals(WitnessProcess(25359, 800_000), CoDeathPolicy.parseIdentity("25359:800000"))
        assertNull(CoDeathPolicy.parseIdentity("absent"))
        assertNull(CoDeathPolicy.parseIdentity("0:1"))
    }

    @Test fun absentAdbdIsACoDeathOnlyWithCgroupEvidence() {
        val gone = CoDeathPolicy.classify(input(after = WitnessObs.Absent))
        assertEquals(ShizukuDeathClass.CO_DEATH, gone.deathClass)
        assertEquals("cgroup_owner_adbd_gone", gone.reason)
        assertEquals("after:25359:800000", gone.adbdEpoch)
        assertEquals("absent", gone.adbdAfter)
        val unlinked = CoDeathPolicy.classify(input(before = null, after = WitnessObs.Absent))
        assertEquals(ShizukuDeathClass.UNKNOWN, unlinked.deathClass)
        assertEquals("adbd_absent", unlinked.reason)
        assertFalse(unlinked.final)
    }

    @Test fun changedAdbdWithoutLinkIsUnknown() {
        val foreign = server.copy(cgroup = "0::/system/uid_0/pid_999")
        val e = CoDeathPolicy.classify(input(
            lastServer = foreign, after = WitnessObs.Seen(adbdStartingAtMs(16_000_000)), nowUptime = 16_100_000,
        ))
        assertEquals(ShizukuDeathClass.UNKNOWN, e.deathClass)
        assertEquals("adbd_changed_unlinked", e.reason)
        assertTrue(e.final)
    }

    @Test fun timingWindowBoundariesAreInclusiveWithTheirSlack() {
        val foreign = server.copy(cgroup = null)
        fun cls(adbdStartMs: Long, alive: Long? = 14_990_000) = CoDeathPolicy.classify(
            input(lastServer = foreign, after = WitnessObs.Seen(adbdStartingAtMs(adbdStartMs)), aliveUptime = alive),
        ).deathClass
        val upper = 15_000_000 + CoDeathPolicy.WINDOW_UPPER_SLACK_MS
        val lower = 14_990_000 - CoDeathPolicy.WINDOW_LOWER_SLACK_MS
        assertEquals(ShizukuDeathClass.CO_DEATH, cls(upper))
        assertEquals(ShizukuDeathClass.UNKNOWN, cls(upper + 10))
        assertEquals(ShizukuDeathClass.CO_DEATH, cls(lower))
        assertEquals(ShizukuDeathClass.UNKNOWN, cls(lower - 10))
        // A death localized only to more than five minutes cannot be attributed by timing.
        val widest = 15_000_000 - CoDeathPolicy.MAX_TIMING_WINDOW_MS
        assertEquals(ShizukuDeathClass.CO_DEATH, cls(15_000_000, alive = widest))
        assertEquals(ShizukuDeathClass.UNKNOWN, cls(15_000_000, alive = widest - 1))
    }

    @Test fun staleOrCrossBootClocksNeverProduceACoDeath() {
        val foreign = server.copy(cgroup = null)
        // A last-alive mark later than the detection (previous boot) is dropped from the window.
        val stale = CoDeathPolicy.classify(input(lastServer = foreign, aliveUptime = 15_000_001))
        assertNull(stale.windowStartUptimeMs)
        assertEquals(ShizukuDeathClass.UNKNOWN, stale.deathClass)
        // adbd "older" than its predecessor, or a server started after "now": a boot boundary.
        val rebooted = CoDeathPolicy.classify(input(after = WitnessObs.Seen(WitnessProcess(400, 1_000))))
        assertEquals("clock_discontinuity", rebooted.reason)
        assertEquals(ShizukuDeathClass.UNKNOWN, rebooted.deathClass)
        assertEquals("clock_discontinuity", CoDeathPolicy.classify(input(nowUptime = 8_000_000)).reason)
        assertEquals("clock_discontinuity",
            CoDeathPolicy.classify(input(detectedUptime = 15_100_000, nowUptime = 15_060_000)).reason)
    }

    @Test fun clockTicksAreAParameter() {
        assertEquals(123_450L, CoDeathPolicy.ticksToUptimeMs(12_345, 100))
        assertEquals(2_333L, CoDeathPolicy.ticksToUptimeMs(7, 3))
        assertEquals(12_345L, CoDeathPolicy.ticksToUptimeMs(12_345, 1_000))
        assertEquals(Long.MAX_VALUE / 1_000, CoDeathPolicy.ticksToUptimeMs(Long.MAX_VALUE / 1_000, 1_000))
        assertThrows(IllegalArgumentException::class.java) { CoDeathPolicy.ticksToUptimeMs(1, 0) }
        // CLK_TCK 1000: the same moments expressed in ms ticks classify identically.
        val ms = input(
            lastServer = server.copy(startTicks = 9_000_000),
            before = oldAdbd.copy(startTicks = 8_000_000),
            after = WitnessObs.Seen(newAdbd.copy(startTicks = 15_000_000)),
            clkTck = 1_000,
        )
        val e = CoDeathPolicy.classify(ms)
        assertEquals(ShizukuDeathClass.CO_DEATH, e.deathClass)
        assertEquals(15_000_000L, e.adbdAfterStartUptimeMs)
        assertEquals(1_000L, e.clkTck)
    }

    @Test fun cgroupOwnerIsTheFinalPidComponent() {
        assertEquals(25359, CoDeathPolicy.cgroupOwnerPid("0::/system/uid_0/pid_25359"))
        assertEquals(25359, CoDeathPolicy.cgroupOwnerPid("/system/uid_0/pid_25359"))
        assertEquals(1, CoDeathPolicy.cgroupOwnerPid("0::/uid_2000/pid_1/"))
        assertNull(CoDeathPolicy.cgroupOwnerPid("0::/system/uid_0/pid_25359/child"))
        assertNull(CoDeathPolicy.cgroupOwnerPid("4:cpuset:/foreground"))
        assertNull(CoDeathPolicy.cgroupOwnerPid("0::/"))
        assertNull(CoDeathPolicy.cgroupOwnerPid("0::/uid_0/pid_0"))
        assertNull(CoDeathPolicy.cgroupOwnerPid(null))
    }

    @Test fun evidenceRoundTripsAndRejectsForeignText() {
        for (e in listOf(
            CoDeathPolicy.classify(input()),
            CoDeathPolicy.classify(input(after = WitnessObs.Unobserved, aliveUptime = null, lastServer = server.copy(cgroup = null))),
        )) {
            val text = e.encode()
            assertFalse(text.contains('\n'))
            assertEquals(e, CoDeathEvidence.decode(text))
        }
        val json = CoDeathPolicy.classify(input()).encode()
        assertTrue(json.contains("\"class\":\"co_death\""))
        assertTrue(json.contains("\"server_cgroup\":\"0::/system/uid_0/pid_25359\""))
        assertNull(CoDeathEvidence.decode(null))
        assertNull(CoDeathEvidence.decode(""))
        assertNull(CoDeathEvidence.decode("not json"))
        assertNull(CoDeathEvidence.decode("{\"class\":\"co_death\"}"))
        assertNull(CoDeathEvidence.decode(json.replace("co_death", "mystery")))
    }

    @Test fun aDeathAppliesOnlyToTheIncidentItOpened() {
        val e = CoDeathPolicy.classify(input())
        assertEquals(ShizukuDeathClass.CO_DEATH, CoDeathPolicy.applicableClass(e, wall + 30_000))
        assertEquals(ShizukuDeathClass.CO_DEATH,
            CoDeathPolicy.applicableClass(e, wall + CoDeathPolicy.INCIDENT_LINK_SLACK_MS))
        assertEquals(ShizukuDeathClass.UNKNOWN,
            CoDeathPolicy.applicableClass(e, wall + CoDeathPolicy.INCIDENT_LINK_SLACK_MS + 1))
        assertEquals(ShizukuDeathClass.UNKNOWN, CoDeathPolicy.applicableClass(null, wall))
    }

    @Test fun coDeathHistoryIsBoundedAndKeepsTheCurrentEpoch() {
        val now = 10 * SelfRestartPlan.DAY_MS
        val parsed = CoDeathHistory.parse("100@25400:1500000,bad,200@x y,300@after:1:2,@e,400@")
        assertEquals(listOf(CoDeathHistory.Entry(100, "25400:1500000"), CoDeathHistory.Entry(300, "after:1:2")), parsed)
        assertEquals(emptyList<CoDeathHistory.Entry>(), CoDeathHistory.parse(null))
        val old = now - SelfRestartPlan.DAY_MS - 1
        val history = listOf(CoDeathHistory.Entry(old, "e1"), CoDeathHistory.Entry(old, "e0"))
        val appended = CoDeathHistory.parse(CoDeathHistory.append(history, now, "e1"))
        assertEquals(listOf(CoDeathHistory.Entry(old, "e1"), CoDeathHistory.Entry(now, "e1")), appended)
        assertEquals(2, CoDeathHistory.countForEpoch(appended, "e1"))
        assertEquals(0, CoDeathHistory.countForEpoch(appended, null))
        assertEquals(1, CoDeathHistory.recent(appended, now).size)
        var many = ""
        repeat(CoDeathHistory.MAX_RETAINED + 10) {
            many = CoDeathHistory.append(CoDeathHistory.parse(many), now + it, "e$it")
        }
        assertEquals(CoDeathHistory.MAX_RETAINED, CoDeathHistory.parse(many).size)
        assertThrows(IllegalArgumentException::class.java) { CoDeathHistory.append(emptyList(), now, "a,b") }
        assertThrows(IllegalArgumentException::class.java) { CoDeathHistory.append(emptyList(), now, "a@b") }
    }

    // --- decide(): co-deaths bypass the F2 budget, ordinary deaths do not ---

    private val now = 10 * SelfRestartPlan.DAY_MS
    private val fullF2 = List(SelfRestartPlan.MAX_PER_DAY) { now - (it + 1) * 3_600_000L }
    private val fullIncident = SelfRestartIncident(now - 3_600_000).dispatched(now - 1_800_000).dispatched(now - 900_000)

    private fun decide(
        cls: ShizukuDeathClass,
        epochCount: Int = 0,
        runs: Int = 0,
        vd: Boolean = false,
        adb: Boolean = true,
        history: List<Long> = fullF2,
        incident: SelfRestartIncident? = fullIncident,
    ) = SelfRestartPlan.decide(runs, vd, adb, now, history, incident, cls, epochCount)

    @Test fun coDeathsDispatchWithAFullF2BudgetAndFullIncidentAttempts() {
        assertEquals(SelfRestartPlan.MAX_PER_INCIDENT, fullIncident.attempts)
        assertEquals(SelfRestartDecision.DISPATCH, decide(ShizukuDeathClass.CO_DEATH))
        assertEquals(SelfRestartDecision.DISPATCH, decide(ShizukuDeathClass.CO_DEATH, epochCount = 1))
        assertEquals(SelfRestartDecision.DISPATCH, decide(ShizukuDeathClass.CO_DEATH, incident = null))
    }

    @Test fun ordinaryAndUnknownDeathsKeepTheF2Budget() {
        assertEquals(SelfRestartDecision.SKIP_INCIDENT_BUDGET, decide(ShizukuDeathClass.ORDINARY))
        assertEquals(SelfRestartDecision.SKIP_INCIDENT_BUDGET, decide(ShizukuDeathClass.UNKNOWN))
        assertEquals(SelfRestartDecision.SKIP_BUDGET, decide(ShizukuDeathClass.ORDINARY, incident = null))
        assertEquals(SelfRestartDecision.SKIP_BUDGET, decide(ShizukuDeathClass.UNKNOWN, incident = null))
        // The default class is the pre-item-1 behaviour.
        assertEquals(SelfRestartDecision.SKIP_BUDGET, SelfRestartPlan.decide(0, false, true, now, fullF2, null))
        // An epoch count is irrelevant outside co-deaths.
        assertEquals(SelfRestartDecision.DISPATCH,
            decide(ShizukuDeathClass.ORDINARY, epochCount = 9, history = emptyList(), incident = null))
    }

    @Test fun coDeathsAreCappedPerAdbdEpoch() {
        val cap = CoDeathPolicy.MAX_PER_ADBD_EPOCH
        assertEquals(2, cap)
        assertEquals(SelfRestartDecision.SKIP_CODEATH_EPOCH_BUDGET, decide(ShizukuDeathClass.CO_DEATH, epochCount = cap))
        assertEquals(SelfRestartDecision.SKIP_CODEATH_EPOCH_BUDGET,
            decide(ShizukuDeathClass.CO_DEATH, epochCount = cap, history = emptyList(), incident = null))
        // Budget before adb, as for the F2 gates.
        assertEquals(SelfRestartDecision.SKIP_CODEATH_EPOCH_BUDGET,
            decide(ShizukuDeathClass.CO_DEATH, epochCount = cap, adb = false))
        assertEquals("codeath_epoch_budget", SelfRestartDecision.SKIP_CODEATH_EPOCH_BUDGET.code)
    }

    @Test fun coDeathsKeepTheEarlierGatesAndTheSpacing() {
        val recent = fullIncident.coDeathDispatched(now - SelfRestartPlan.MIN_INTERVAL_MS + 1)
        assertEquals(SelfRestartDecision.SKIP_INTERVAL, decide(ShizukuDeathClass.CO_DEATH, incident = recent))
        val spaced = fullIncident.coDeathDispatched(now - SelfRestartPlan.MIN_INTERVAL_MS)
        assertEquals(SelfRestartDecision.DISPATCH, decide(ShizukuDeathClass.CO_DEATH, incident = spaced))
        assertEquals(SelfRestartDecision.SKIP_ACTIVE_RUNS, decide(ShizukuDeathClass.CO_DEATH, runs = 1, incident = recent))
        assertEquals(SelfRestartDecision.SKIP_VD_BUSY, decide(ShizukuDeathClass.CO_DEATH, vd = true, incident = recent))
        assertEquals(SelfRestartDecision.SKIP_INTERVAL,
            decide(ShizukuDeathClass.CO_DEATH, epochCount = 2, adb = false, incident = recent))
        assertEquals(SelfRestartDecision.SKIP_ADB, decide(ShizukuDeathClass.CO_DEATH, adb = false))
    }

    /** Review D7: a separate, generous co-death 24 h ceiling that never reads or writes the F2 counts. */
    @Test fun coDeathsHaveTheirOwn24hCeiling() {
        val cap = CoDeathPolicy.MAX_CODEATH_PER_DAY
        assertEquals(24, cap)
        assertTrue(CoDeathHistory.MAX_RETAINED > cap)
        fun d(recent: Int, cls: ShizukuDeathClass = ShizukuDeathClass.CO_DEATH, epochCount: Int = 0, adb: Boolean = true) =
            SelfRestartPlan.decide(0, false, adb, now, fullF2, fullIncident, cls, epochCount, recent)
        assertEquals(SelfRestartDecision.DISPATCH, d(cap - 1))
        assertEquals(SelfRestartDecision.SKIP_CODEATH_BUDGET, d(cap))
        assertEquals(SelfRestartDecision.SKIP_CODEATH_BUDGET, d(cap + 5, adb = false))
        // The per-epoch cap is checked first; the earlier gates still win.
        assertEquals(SelfRestartDecision.SKIP_CODEATH_EPOCH_BUDGET, d(cap, epochCount = CoDeathPolicy.MAX_PER_ADBD_EPOCH))
        assertEquals(SelfRestartDecision.SKIP_ACTIVE_RUNS,
            SelfRestartPlan.decide(1, false, true, now, emptyList(), null, ShizukuDeathClass.CO_DEATH, 0, cap))
        assertEquals("codeath_budget", SelfRestartDecision.SKIP_CODEATH_BUDGET.code)
        // Ordinary / unknown deaths ignore the co-death count entirely (they keep the F2 rules).
        for (cls in listOf(ShizukuDeathClass.ORDINARY, ShizukuDeathClass.UNKNOWN)) {
            assertEquals(SelfRestartDecision.DISPATCH,
                SelfRestartPlan.decide(0, false, true, now, emptyList(), null, cls, 0, cap + 100))
        }
        // An empty F2 history stays empty and the co-death cap does not depend on it.
        assertEquals(SelfRestartDecision.SKIP_CODEATH_BUDGET,
            SelfRestartPlan.decide(0, false, true, now, emptyList(), null, ShizukuDeathClass.CO_DEATH, 0, cap))
        assertEquals("codeath_budget",
            ExternalSelfRestartPlan.decide(false, false, 0, false, now, fullF2, null, ShizukuDeathClass.CO_DEATH, 0, cap))
        // A flapping adbd (new epoch per restart, spaced 5 min) is stopped by the 24 h ceiling.
        var history = ""
        var t = now
        var dispatched = 0
        while (true) {
            val parsed = CoDeathHistory.parse(history)
            val decision = SelfRestartPlan.decide(0, false, true, t, emptyList(), null, ShizukuDeathClass.CO_DEATH,
                0, CoDeathHistory.recent(parsed, t).size)
            if (decision != SelfRestartDecision.DISPATCH) {
                assertEquals(SelfRestartDecision.SKIP_CODEATH_BUDGET, decision)
                break
            }
            history = CoDeathHistory.append(parsed, t, "flap$dispatched")
            dispatched++
            t += SelfRestartPlan.MIN_INTERVAL_MS
        }
        assertEquals(cap, dispatched)
    }

    @Test fun aCoDeathDispatchSpendsNoIncidentAttempt() {
        val incident = SelfRestartIncident(now - 60_000)
        val after = incident.coDeathDispatched(now)
        assertEquals(0, after.attempts)
        assertEquals(now, after.lastDispatchWallMs)
        assertEquals(incident.startedAtWallMs, after.startedAtWallMs)
    }

    @Test fun externalRequestsFollowTheSameClassRules() {
        fun d(cls: ShizukuDeathClass, count: Int = 0, incident: SelfRestartIncident? = null) =
            ExternalSelfRestartPlan.decide(false, false, 0, false, now, fullF2, incident, cls, count)
        assertEquals(ExternalSelfRestartPlan.GO, d(ShizukuDeathClass.CO_DEATH, incident = fullIncident))
        assertEquals("codeath_epoch_budget", d(ShizukuDeathClass.CO_DEATH, count = 2))
        assertEquals(SelfRestartDecision.SKIP_BUDGET.code, d(ShizukuDeathClass.ORDINARY))
        assertEquals(SelfRestartDecision.SKIP_INCIDENT_BUDGET.code, d(ShizukuDeathClass.UNKNOWN, incident = fullIncident))
    }

    /**
     * Replay of 2026-12-08: the backstop is already full, then three co-deaths at three adbd
     * restarts each get their dispatches while the F2 history never grows; an ordinary death
     * afterwards is still refused by the backstop.
     */
    @Test fun replayOf20261208DoesNotJamAndOrdinaryDeathsStillPay() {
        var f2 = fullF2
        var coDeaths = ""
        val epochs = listOf("29001:1500000", "29500:3300000", "30010:9400000")
        var t = now
        for (epoch in epochs) {
            var incident = SelfRestartIncident(t)
            repeat(2) {
                val history = CoDeathHistory.parse(coDeaths)
                val decision = SelfRestartPlan.decide(0, false, true, t, f2, incident,
                    ShizukuDeathClass.CO_DEATH, CoDeathHistory.countForEpoch(history, epoch))
                assertEquals(SelfRestartDecision.DISPATCH, decision)
                coDeaths = CoDeathHistory.append(history, t, epoch)
                incident = incident.coDeathDispatched(t)
                t += SelfRestartPlan.MIN_INTERVAL_MS
            }
            assertEquals(SelfRestartDecision.SKIP_CODEATH_EPOCH_BUDGET, SelfRestartPlan.decide(0, false, true, t, f2,
                incident, ShizukuDeathClass.CO_DEATH, CoDeathHistory.countForEpoch(CoDeathHistory.parse(coDeaths), epoch)))
            assertEquals(0, incident.attempts)
            t += 30 * 60_000L
        }
        assertEquals(fullF2, f2)
        assertEquals(6, CoDeathHistory.recent(CoDeathHistory.parse(coDeaths), t).size)
        f2 = SelfRestartPlan.parseHistory(SelfRestartPlan.appendHistory(f2, now - 1))
        assertEquals(SelfRestartDecision.SKIP_BUDGET,
            SelfRestartPlan.decide(0, false, true, t, f2, SelfRestartIncident(t), ShizukuDeathClass.ORDINARY))
    }
}
