package ai.closepaw.adb

import android.util.AtomicFile
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DrillManifestTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val manifest = DrillManifest("test", 100, 200, 50, true)

    @Test
    fun windowAndBatteryThresholdsAreInclusive() {
        assertTrue(manifest.canFire(100, 50, true))
        assertTrue(manifest.canFire(200, 50, true))
        assertFalse(manifest.canFire(99, 100, true))
        assertFalse(manifest.canFire(201, 100, true))
        assertFalse(manifest.canFire(150, 49, true))
    }

    @Test
    fun idleIsRequiredOnlyWhenRequested() {
        assertFalse(manifest.canFire(150, 100, false))
        assertTrue(manifest.copy(requireIdle = false).canFire(150, 100, false))
    }

    @Test
    fun consumedAndDisarmedManifestsAreInert() {
        assertFalse(manifest.copy(consumed = true).canFire(150, 100, true))
        val disarmed: DrillManifest? = null
        assertFalse(disarmed.canFire(150, 100, true))
    }

    @Test
    fun anArmedManifestCanStartAnotherCycleWhileTheWindowRemainsOpen() {
        assertEquals(DrillManifestAction.WAIT, manifest.nextAction(99, 100, true))
        assertEquals(DrillManifestAction.START_CYCLE, manifest.nextAction(100, 50, true))
        assertEquals(DrillManifestAction.WAIT, manifest.nextAction(120, 49, true))
        assertEquals(DrillManifestAction.WAIT, manifest.nextAction(150, 50, false))
        assertEquals(DrillManifestAction.START_CYCLE, manifest.nextAction(200, 50, true))
        assertEquals(DrillManifestAction.FINISH_WINDOW, manifest.nextAction(201, 49, false))
    }

    @Test
    fun consumedAndMissingManifestsStayInertEvenAfterTheWindowCloses() {
        val consumed = manifest.copy(consumed = true)
        val disarmed: DrillManifest? = null
        for (now in listOf(150L, 201L)) {
            assertEquals(DrillManifestAction.WAIT, consumed.nextAction(now, 100, true))
            assertEquals(DrillManifestAction.WAIT, disarmed.nextAction(now, 100, true))
        }
    }

    @Test
    fun consumptionPersistsForTheMatchingManifestAndCannotConsumeAReplacement() {
        val filesDir = temp.newFolder()
        val manifestFile = filesDir.resolve("manifest.json")
        val pendingFile = filesDir.resolve("manifest.pending")
        mockkConstructor(AtomicFile::class)
        try {
            every { anyConstructed<AtomicFile>().readFully() } answers { manifestFile.readBytes() }
            every { anyConstructed<AtomicFile>().startWrite() } answers { pendingFile.outputStream() }
            every { anyConstructed<AtomicFile>().finishWrite(any()) } answers {
                firstArg<FileOutputStream>().close()
                check(pendingFile.renameTo(manifestFile))
            }
            val requirements = DrillManifestRequirements(100, 200, 50, true)
            assertFalse(DrillManifestStore.consume(filesDir, "missing"))

            val armed = requireNotNull(DrillManifestStore.arm(filesDir, requirements) { true })
            assertEquals(armed, DrillManifestStore.peek(filesDir))
            assertFalse(DrillManifestStore.consume(filesDir, "unrelated"))
            assertEquals(armed, DrillManifestStore.peek(filesDir))

            assertTrue(DrillManifestStore.consume(filesDir, armed.id))
            val consumed = DrillManifestStore.peek(filesDir)
            assertEquals(armed.copy(consumed = true), consumed)
            assertEquals(DrillManifestAction.WAIT, consumed.nextAction(150, 100, true))
            assertTrue(DrillManifestStore.consume(filesDir, armed.id))

            assertTrue(DrillManifestStore.disarm(filesDir))
            assertNull(DrillManifestStore.peek(filesDir))
            val replacement = DrillManifestStore.arm(filesDir, requirements) { true }
            assertNotNull(replacement)
            assertFalse(DrillManifestStore.consume(filesDir, armed.id))
            assertEquals(replacement, DrillManifestStore.peek(filesDir))
        } finally {
            unmockkConstructor(AtomicFile::class)
        }
    }
}
