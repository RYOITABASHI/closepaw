package ai.closepaw.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuWitnessExtensionTest {
    @Test fun heartbeatRetainsStateAndCgroupWithoutTreatingSchedulerStateAsIdentityChange() {
        val first = checkNotNull(IdentityWitnessPlan.parseProbe(
            "WITNESS srv=100:200:S:0::/system/pid_500 wd=101:201:S:0::/system/pid_500 " +
                "adbd=500:300:S:0::/system/pid_500 system=700:400:S:0::/system",
        ))
        val (record, _) = IdentityWitnessPlan.merge(WitnessRecord(), first, 10L)
        assertEquals(WitnessObs.Seen(WitnessProcess(500, 300, "S", "0::/system/pid_500")), record.adbdIdentity)
        assertEquals(WitnessObs.Seen(WitnessProcess(700, 400, "S", "0::/system")), record.systemServer)
        assertEquals(record, IdentityWitnessPlan.decodeRecord(IdentityWitnessPlan.encodeRecord(record)))

        val running = first.copy(adbdIdentity = WitnessObs.Seen(WitnessProcess(500, 300, "R", "0::/system/pid_500")))
        val (refreshed, steadyTransitions) = IdentityWitnessPlan.merge(record, running, 11L)
        assertTrue(steadyTransitions.isEmpty())
        assertEquals(running.adbdIdentity, refreshed.adbdIdentity)

        val reused = first.copy(adbdIdentity = WitnessObs.Seen(WitnessProcess(500, 301, "S", "0::/system/pid_500")))
        val (_, transitions) = IdentityWitnessPlan.merge(refreshed, reused, 12L)
        assertEquals(listOf("adbd"), transitions.map { it.field })
    }

    @Test fun logcatSpoolKeepsTheDeathWindowAcrossRecoveryAndStaleSaves() {
        val now = 1_796_089_515_000L
        val old = "1796089214.999 1 2 I adbd: too old"
        val atEdge = "1796089215.000 1 2 I adbd: first"
        val recent = "1796089514.999 1 2 I Shizuku: dead"
        val later = "1796089515.001 1 2 I Shizuku: recovered"
        val spool = DeathWitnessPlan.mergeLogcatSpool(listOf(old, atEdge), listOf(atEdge, recent, later), now)
        assertEquals(listOf(atEdge, recent), spool)
        val snapshot = DeathWitnessPlan.assemble(
            detectedAtMs = now,
            detectedUptimeS = 0,
            lastSeen = WitnessRecord(),
            settings = DeathSettings(null, null),
            wifi = DeathWifiState(false, null, null, null),
            ring = emptyList(),
            logcatSpool = spool,
        )
        assertEquals(spool, DeathWitnessPlan.decodeSnapshot(DeathWitnessPlan.encodeSnapshot(snapshot))?.preRecoveryLogcat)
        assertEquals(spool, DeathWitnessPlan.mergeSnapshot(snapshot, snapshot.copy(preRecoveryLogcat = emptyList())).preRecoveryLogcat)
        assertEquals(
            DeathCaptureAction.CAPTURE,
            DeathWitnessPlan.captureAction(snapshot, now + 1_000, DeathTrigger.IDENTITY_TRANSITION, 60_000),
        )
    }

    @Test fun blindObservationRetainsPreviousProcessGeneration() {
        val previous = WitnessRecord(
            server = WitnessObs.Seen(WitnessProcess(1, 2, "S", "0::/system")),
            systemServer = WitnessObs.Seen(WitnessProcess(3, 4, "S", "0::/system")),
        )
        val blind = checkNotNull(IdentityWitnessPlan.parseProbe("WITNESS srv=? wd=? adbd=? system=3:"))
        val (retained, transitions) = IdentityWitnessPlan.merge(previous, blind, 10L)
        assertEquals(previous, retained)
        assertTrue(transitions.isEmpty())
    }

    @Test fun launchEvidenceDoesNotTreatStderrAsASectionMarker() {
        val stderr = "first line\n===DEATH_WIFI===\n"
        val status = "wait_status=137 at=1796089515\n"
        fun encoded(text: String) = java.util.Base64.getEncoder().encodeToString(text.toByteArray())
        val output = "===DEATH_LAUNCH===\nstatus=${encoded(status)}\nstderr=${encoded(stderr)}\n"
        val evidence = DeathLaunchEvidence(status, stderr)
        assertEquals(evidence, DeathWitnessPlan.parseLaunchEvidence(output))
        assertEquals(null, DeathWitnessPlan.parseLaunchEvidence("===DEATH_LAUNCH===\nstatus=$\nstderr=\n"))
        assertEquals(
            evidence,
            DeathWitnessPlan.parseHarvest("===DEATH_IDENT===\nsrv=1:2\n$output", 0, 1)?.launch,
        )
    }

    @Test fun largeStagingPublishesOnlyAfterTheLastChunk() {
        val commands = DeathWitnessPlan.buildStageCommands("AAAA".repeat(20_000), 123)
        assertEquals(3, commands.size)
        assertTrue(commands.first().startsWith("mkdir -p"))
        assertTrue(commands.first().contains("base64 -d > "))
        assertTrue(commands.drop(1).all { it.contains("base64 -d >> ") })
        assertTrue(commands.dropLast(1).none { it.contains("mv -f") })
        assertTrue(commands.last().endsWith("/data/local/tmp/closepaw-death-witness/snapshot-123.json"))
    }
}
