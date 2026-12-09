package ai.closepaw.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
        val samples = (0L..120_000L step 30_000L).map { sample(it) }
        assertFalse(samples.dropLast(1).hasQualifyingSkip(droppedAt))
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
