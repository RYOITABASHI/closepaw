package ai.closepaw.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

class DrillPart2ResultTest {
    private val attached = DrillPart2State(
        ShizukuServerIdentity.Present(pid = 10, startTicks = 50),
        appPid = 20,
        binderState = ShizukuBinderState.ATTACHED,
    )
    private val droppedAt = 1_000L

    @Test
    fun reacceptanceRequiresSameServerIdentityAndAppPidAndInWindowEvent() {
        assertEquals(DrillPart2Outcome.REACCEPTANCE, classify(attached, 100))
        assertEquals(DrillPart2Outcome.REACCEPTANCE, classify(attached, 200))
        assertEquals(DrillPart2Outcome.FAILED, classify(attached, 99))
        assertEquals(DrillPart2Outcome.FAILED, classify(attached, 201))
        assertEquals(DrillPart2Outcome.FAILED, classify(attached, null))
        assertEquals(
            DrillPart2Outcome.FAILED,
            classify(attached.copy(serverIdentity = ShizukuServerIdentity.Present(10, 51)), 150),
        )
    }

    @Test
    fun regenerationRequiresChangedAppPidAndAttachedBinder() {
        assertEquals(DrillPart2Outcome.REGENERATION, classify(attached.copy(appPid = 21), 150))
        assertEquals(
            DrillPart2Outcome.FAILED,
            classify(attached.copy(appPid = 21, binderState = ShizukuBinderState.RECEIVED), 150),
        )
    }

    @Test
    fun missingServerIdentityCannotProveReacceptance() {
        for (identity in listOf(null, ShizukuServerIdentity.Absent)) {
            val unknown = attached.copy(serverIdentity = identity)
            assertEquals(
                DrillPart2Outcome.FAILED,
                classifyDrillPart2Path(unknown, unknown, 150, 100, 200),
            )
        }
    }

    @Test
    fun recoveryCheckpointRetainsPreStateSamplesAndDeadline() {
        val checkpoint = DrillPart2Result(
            manifestId = "trial",
            startedAtMs = 100,
            pre = attached,
            samples = listOf(
                DrillPart2Sample(
                    atMs = 120_000,
                    elapsedSinceDropMs = 119_000,
                    decision = "SKIP_ADB",
                    decisionAtMs = 119_998,
                    binderState = ShizukuBinderState.UNAVAILABLE,
                    inventoryUnavailable = true,
                    writeRefused = false,
                ),
            ),
            droppedAtMs = 1_000,
            releasedAtMs = 130_000,
            releasedElapsedMs = 250_000,
            bootCount = 2,
            dropConfirmed = true,
            priorCycles = listOf(DrillPart2Result(
                manifestId = "trial",
                startedAtMs = 10,
                pre = attached,
                samples = listOf(sample(0)),
                outcome = DrillPart2Outcome.NO_NATURAL_DEATH,
                cycleEndedElapsedMs = 900,
            )),
        )
        assertEquals(checkpoint, DrillPart2Result.decode(checkpoint.encode()))
    }

    @Test
    fun naturalDeathRequiresTwoMinutesOfContinuousEvidenceAndAFreshSkip() {
        val samples = (0L..120_000L step 15_000L).map { sample(it) }
        assertFalse(samples.filter { it.atMs <= droppedAt + 90_000 }.hasQualifyingSkip(droppedAt))
        assertTrue(samples.hasQualifyingSkip(droppedAt))
        val earlier = samples.last().copy(decisionAtMs = droppedAt + 119_999)
        val future = samples.last().copy(decisionAtMs = droppedAt + 120_001)
        val dispatch = samples.last().copy(decision = "DISPATCH")
        val missing = samples.last().copy(decisionAtMs = null)
        for (last in listOf(earlier, future, dispatch, missing)) {
            assertFalse((samples.dropLast(1) + last).hasQualifyingSkip(droppedAt))
        }
    }

    @Test
    fun aSamplingGapOrNonqualifyingObservationRestartsTheTwoMinuteClock() {
        val samples = (0L..120_000L step 30_000L).map { sample(it) }
        val middle = samples[2]
        assertFalse(samples.filterNot { it == middle }.hasQualifyingSkip(droppedAt))
        for (interrupted in listOf(
            middle.copy(binderState = ShizukuBinderState.ATTACHED),
            middle.copy(inventoryUnavailable = false),
            middle.copy(writeRefused = true),
        )) {
            val recovered = samples.toMutableList()
            recovered[2] = interrupted
            assertFalse(recovered.hasQualifyingSkip(droppedAt))
            recovered += sample(150_000)
            recovered += sample(180_000)
            assertFalse(recovered.hasQualifyingSkip(droppedAt))
            recovered += sample(210_000)
            assertTrue(recovered.hasQualifyingSkip(droppedAt))
        }
    }

    @Test
    fun onlyTheLatestContinuousEvidenceCanQualify() {
        val qualified = (0L..120_000L step 30_000L).map { sample(it) }
        assertFalse((qualified + sample(150_001)).hasQualifyingSkip(droppedAt))
        assertFalse(
            (qualified + sample(150_000).copy(binderState = ShizukuBinderState.RECEIVED))
                .hasQualifyingSkip(droppedAt),
        )
    }

    @Test
    fun aDecisionMustRemainFreshAtTheLatestSample() {
        val previous = (0L..150_000L step 30_000L).map { sample(it) }
        assertTrue(
            (previous + sample(180_000).copy(decisionAtMs = droppedAt + 150_000))
                .hasQualifyingSkip(droppedAt),
        )
        assertFalse(
            (previous + sample(180_000).copy(decisionAtMs = droppedAt + 149_999))
                .hasQualifyingSkip(droppedAt),
        )
    }

    @Test
    fun aWallClockStepCannotQualifyBeforeTwoMinutesOfElapsedSamples() {
        val samples = (0L..120_000L step 30_000L).map { wallDelta ->
            sample(wallDelta).copy(elapsedSinceDropMs = wallDelta / 2)
        }
        assertFalse(samples.hasQualifyingSkip(droppedAt))
    }

    @Test
    fun windowSeparatesNoDeathFromAnUnqualifiedDeath() {
        val session = DrillPart2Result.resume("trial", droppedAt, null)
        val healthy = session.recordSample(
            sample(0).copy(binderState = ShizukuBinderState.ATTACHED),
            attached, sampledElapsedMs = 1_000, currentBootCount = 2,
        )
        assertEquals(DrillPart2Outcome.NO_NATURAL_DEATH_IN_WINDOW, healthy.windowOutcome().outcome)

        val dead = healthy.recordSample(
            sample(15_000), unavailable, sampledElapsedMs = 16_000, currentBootCount = 2,
        )
        assertEquals(DrillPart2Outcome.DEATH_OBSERVED_UNQUALIFIED, dead.windowOutcome().outcome)
        assertEquals("window_ended_during_death", dead.windowOutcome().reason)
    }

    @Test
    fun deathBeforeBaselineKeepsPreUnknownReasonAfterAttachment() {
        val dead = DrillPart2Result.resume("trial", droppedAt, null).recordSample(
            sample(0), unavailable, sampledElapsedMs = 1_000, currentBootCount = 2,
        )
        assertEquals(null, dead.deathPre)
        val recovered = dead.recordSample(
            sample(15_000).copy(binderState = ShizukuBinderState.ATTACHED),
            attached, sampledElapsedMs = 16_000, currentBootCount = 2,
        )
        assertEquals(attached, recovered.pre)
        val restored = DrillPart2Result.decode(JSONObject(recovered.encode().toString()))
        assertEquals(
            DrillPart2DeathStretch(droppedAt, droppedAt + 15_000, pre = null),
            restored.closedDeathStretches.single(),
        )
        assertEquals(DrillPart2Outcome.DEATH_OBSERVED_UNQUALIFIED, recovered.windowOutcome().outcome)
        assertEquals("pre_unknown", recovered.windowOutcome().reason)
    }

    @Test
    fun uncontrolledReleaseCanStillClassifyAsReacceptance() {
        val firing = DrillPart2Result(
            manifestId = "trial", startedAtMs = 100, pre = attached, uncontrolledRelease = true,
        )
        val classified = firing.withRecovery(
            attached, DrillPart2RecoveryEvidence(reacceptedAtMs = 150, dispatchCount = 0), 100, 200,
        )
        assertEquals(DrillPart2Outcome.REACCEPTANCE, classified.outcome)
        assertTrue(DrillPart2Result.decode(classified.encode()).uncontrolledRelease)
    }

    @Test
    fun disconnectedAndNonIdleSamplesAreRecordedAndCanQualify() {
        val initial = DrillPart2Result.resume("trial", droppedAt, null)
        val session = (0L..120_000L step 15_000L).fold(initial) { result, elapsed ->
            result.recordSample(
                sample(elapsed).copy(channelConnected = false, deviceIdle = false, batteryPct = 23),
                unavailable, sampledElapsedMs = elapsed, currentBootCount = 2,
            )
        }
        val restored = DrillPart2Result.decode(session.encode())
        assertEquals(false, restored.samples.last().channelConnected)
        assertEquals(false, restored.samples.last().deviceIdle)
        assertEquals(23, restored.samples.last().batteryPct)
        assertTrue(restored.samples.hasQualifyingSkip(droppedAt))
    }

    @Test
    fun serializedCheckpointResumesTheSameWindowSession() {
        val first = DrillPart2Result.resume("trial", droppedAt, null).recordSample(
            sample(0), unavailable, sampledElapsedMs = 1_000, currentBootCount = 2,
        )
        val checkpoint = DrillPart2Result.decode(JSONObject(first.encode().toString()))
        val resumed = DrillPart2Result.resume("trial", droppedAt + 15_000, checkpoint).recordSample(
            sample(15_000), unavailable.copy(appPid = 21), sampledElapsedMs = 16_000, currentBootCount = 2,
        )
        assertEquals(first.manifestId, resumed.manifestId)
        assertEquals(first.startedAtMs, resumed.startedAtMs)
        assertEquals(first.deathStartedAtMs, resumed.deathStartedAtMs)
        assertEquals(listOf(sample(0), sample(15_000)), resumed.samples)
        assertTrue(resumed.priorCycles.isEmpty())
    }

    @Test
    fun receivedBinderKeepsUncontrolledRecoveryContext() {
        val session = DrillPart2Result.resume("trial", droppedAt, null).copy(pre = attached)
        val dead = session.recordSample(sample(0), unavailable, 1_000, 2)
        val received = unavailable.copy(binderState = ShizukuBinderState.RECEIVED)
        val restoring = dead.recordSample(sample(15_000).copy(binderState = received.binderState), received, 16_000, 2)
        assertEquals(dead.deathStartedAtMs, restoring.deathStartedAtMs)
        assertEquals(attached, restoring.deathPre)
    }

    @Test
    fun legacySamplesDecodeWithoutGateFieldsAndKeepDeathEvidence() {
        val legacy = DrillPart2Result("trial", droppedAt, attached, samples = listOf(sample(0)))
        val encoded = JSONObject(
            """
            {
              "manifest_id":"trial",
              "started_at_ms":1000,
              "pre":{"server_identity":{"pid":10,"start_ticks":50},"app_pid":20,"binder_state":"ATTACHED"},
              "samples":[{"at_ms":1000,"elapsed_since_drop_ms":0,"decision":"SKIP_ADB","decision_at_ms":1000,
                          "binder_state":"UNAVAILABLE","inventory_unavailable":true,"write_refused":false}],
              "dropped_at_ms":null,"released_at_ms":null,"released_elapsed_ms":null,"boot_count":null,
              "post":null,"outcome":null,"reason":null,"reaccepted_at_ms":null,"dispatch_count":null,
              "prior_cycles":[],"cycle_ended_elapsed_ms":null,"drop_confirmed":false,
              "local_adb_state":null,"paired":null
            }
            """.trimIndent(),
        )
        val checkpoint = DrillPart2Result.decode(encoded)
        val current = checkpoint.encode()
        val oldSample = encoded.getJSONArray("samples").getJSONObject(0)
        val currentSample = current.getJSONArray("samples").getJSONObject(0)
        for (key in encoded.keys()) {
            assertTrue("Missing legacy result field $key", current.has(key))
        }
        for (key in oldSample.keys()) {
            assertEquals(oldSample.get(key).toString(), currentSample.get(key).toString())
        }
        val resumed = DrillPart2Result.resume("trial", droppedAt + 15_000, checkpoint)
        assertEquals(legacy.samples, resumed.priorCycles.single().samples)
        assertEquals(DrillPart2Outcome.DEATH_OBSERVED_UNQUALIFIED, resumed.windowOutcome().outcome)
    }

    private val unavailable = attached.copy(serverIdentity = null, binderState = ShizukuBinderState.UNAVAILABLE)

    private fun sample(elapsedMs: Long) = DrillPart2Sample(
        atMs = droppedAt + elapsedMs,
        elapsedSinceDropMs = elapsedMs,
        decision = "SKIP_ADB",
        decisionAtMs = droppedAt + elapsedMs,
        binderState = ShizukuBinderState.UNAVAILABLE,
        inventoryUnavailable = true,
        writeRefused = false,
    )

    private fun classify(post: DrillPart2State, eventAtMs: Long?) =
        classifyDrillPart2Path(attached, post, eventAtMs, 100, 200)
}
