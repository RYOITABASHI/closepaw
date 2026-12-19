package ai.closepaw.platform.virtualdisplay

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VdTaskTrackerTest {
    private val roots = mutableMapOf<Int, List<DisplayTask>>(
        0 to listOf(DisplayTask(1, "app")),
        7 to listOf(DisplayTask(2, "app")),
        8 to listOf(DisplayTask(3, "app")),
    )
    private val tracker = VdTaskTracker("run", { setOf(7, 8) }, roots::get, limit = 2)

    private fun registerRoots(vararg ids: Int) {
        val before = checkNotNull(tracker.snapshot(7))
        val after = ids.map { DisplayTask(it, "app") } + roots.getValue(7)
        roots[7] = after
        tracker.register(VdTaskTracker.Launch(before, "app", 7, 100L, VdTaskTracker.Origin.SHELL), after)
    }

    @Test fun runEndOnlyClosesThisRunsRegistrationsAndPreservesLastOnEmptyRelease() = runTest {
        val writes = mutableListOf<Int>()
        val cleanup = VdTaskCleanup(tracker, { setOf(4) }, { id ->
            writes.add(id)
            roots[7] = roots.getValue(7).filterNot { it.taskId == id }
            true
        }, {})
        registerRoots(4)
        assertThat(cleanup.closeRun(7, keepTasks = false)?.refused).isEqualTo(1)
        registerRoots(5)
        assertThat(cleanup.closeRun(7, keepTasks = false)).isEqualTo(VdTaskCleanup.Result(removed = 1))
        assertThat(writes).containsExactly(5)
        assertThat(tracker.ids(7)).containsExactly(4)
        tracker.forget(4)
        cleanup.close(7)
        assertThat(VdTaskCleanup.last).isEqualTo(VdTaskCleanup.Result(removed = 1))
    }

    @Test fun runEndHonorsKeepTasksAndUnknownProtection() = runTest {
        registerRoots(4)
        val cleanup = VdTaskCleanup(tracker, { null }, { error("unexpected write") })
        assertThat(cleanup.closeRun(7, keepTasks = true)).isNull()
        assertThat(cleanup.closeRun(7, keepTasks = false)?.failed).isEqualTo(1)
        assertThat(cleanup.closeRun(7, keepTasks = false)).isNull()
        assertThat(tracker.ids(7)).containsExactly(4)
    }

    @Test fun cleanupRunsWhileReportIsPendingAndReuseWaitsForCompletion() = runTest {
        val seq = RunEndRestoreSequencer(this)
        val events = mutableListOf<String>()
        seq.expectResultReport()
        seq.onTaskEnded(cleanup = {
            events.add("cleanup")
            delay(250)
        }) { events.add("restore") }
        launch { seq.awaitRunEnd(); events.add("reuse") }
        testScheduler.runCurrent()
        assertThat(events).containsExactly("cleanup")
        seq.resultReported()
        testScheduler.advanceUntilIdle()
        assertThat(events).containsExactly("cleanup", "restore", "reuse").inOrder()
    }

    @Test fun onlyNewMatchingUnpinnedRootsAreOwned() {
        val before = checkNotNull(tracker.snapshot(7))
        assertThat(before).containsExactly(1, 2, 3)
        val after = (1..4).map { DisplayTask(it, "app") } +
            listOf(DisplayTask(5, "other"), DisplayTask(6, "app", pinned = true))
        tracker.register(VdTaskTracker.Launch(before, "app", 7, 42L, VdTaskTracker.Origin.INTENT), after)
        assertThat(tracker.ids(7)).containsExactly(4)
        assertThat(tracker.newest(7, "app")).isEqualTo(
            VdTaskTracker.Task(4, "app", 7, "run", 42L, VdTaskTracker.Origin.INTENT)
        )
        roots.remove(8)
        assertThat(tracker.snapshot(7)).isNull()
    }

    @Test fun mainOtherDisplayDisappearanceAndPinningRevokeOwnership() {
        registerRoots(4, 5)
        tracker.observe(0, listOf(DisplayTask(4, "app")))
        tracker.observe(8, listOf(DisplayTask(5, "app")))
        assertThat(tracker.count).isEqualTo(0)
        registerRoots(6, 7)
        tracker.observe(7, listOf(DisplayTask(6, "app", pinned = true)))
        assertThat(tracker.count).isEqualTo(0)
        tracker.snapshot(7)
        assertThat(tracker.count).isEqualTo(0)
    }

    @Test fun frontmostNewDuplicateWinsAndOverflowOnlyDropsTracking() {
        registerRoots(4)
        registerRoots(6, 5)
        assertThat(tracker.newest(7, "app")?.taskId).isEqualTo(6)
        assertThat(tracker.ids(7)).containsExactly(5, 6).inOrder()
        assertThat(roots.getValue(7)).contains(DisplayTask(4, "app"))
        assertThat(tracker.permits(8, 6, emptySet())).isFalse()
    }

    @Test fun gateLogsUnregisteredAndProtectedAndConfirmsOnlyEligibleRemoval() = runTest {
        registerRoots(4, 5)
        val refused = mutableListOf<Int>()
        val writes = mutableListOf<Int>()
        val cleanup = VdTaskCleanup(tracker, { setOf(4) }, { id ->
            writes.add(id)
            roots[7] = roots.getValue(7).filterNot { it.taskId == id }
            true
        }, { refused.add(it) })
        assertThat(cleanup.close(7, listOf(99, 4, 5))).isEqualTo(VdTaskCleanup.Result(1, 0, 2))
        assertThat(refused).containsExactly(99, 4)
        assertThat(writes).containsExactly(5)
        assertThat(testScheduler.currentTime).isEqualTo(250L)
    }

    @Test fun unknownProtectionAndIncompleteSnapshotPreventWrites() = runTest {
        registerRoots(4)
        val unknown = VdTaskCleanup(tracker, { null }, { error("unexpected write") })
        assertThat(unknown.close(7).failed).isEqualTo(1)
        roots.remove(8)
        val incomplete = VdTaskCleanup(tracker, { emptySet() }, { error("unexpected write") })
        assertThat(incomplete.close(7).failed).isEqualTo(1)
    }

    @Test fun lateDisappearanceSucceedsButHandoverDoesNotCountAsRemoval() = runTest {
        registerRoots(4, 5)
        val cleanup = VdTaskCleanup(tracker, { emptySet() }, { true })
        launch {
            delay(300)
            roots[7] = emptyList()
            roots[0] = listOf(DisplayTask(5, "app"))
        }
        assertThat(cleanup.close(7)).isEqualTo(VdTaskCleanup.Result(removed = 1, failed = 1))
        assertThat(tracker.count).isEqualTo(0)
    }

    @Test fun persistentTaskFailsAfterFourPollsWithoutResending() = runTest {
        registerRoots(4)
        var writes = 0
        val cleanup = VdTaskCleanup(tracker, { emptySet() }, { writes++; true })
        assertThat(cleanup.close(7)).isEqualTo(VdTaskCleanup.Result(failed = 1))
        assertThat(writes).isEqualTo(1)
        assertThat(testScheduler.currentTime).isEqualTo(1000L)
    }
}
