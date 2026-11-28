package ai.closepaw.platform.virtualdisplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LastFrameCacheTest {
    private class Reader

    @Test fun emptyCacheHasNoFrame() {
        assertNull(LastFrameCache<Reader, String>().lastFor(Reader(), 0))
    }

    @Test fun reusesTheLastFrameOfTheSameSourceAndGeneration() {
        val cache = LastFrameCache<Reader, String>()
        val reader = Reader()
        cache.remember(reader, 3, "frame-1")
        assertEquals("frame-1", cache.lastFor(reader, 3))
        assertEquals("frame-1", cache.lastFor(reader, 3)) // repeated reads on a static screen
        cache.remember(reader, 3, "frame-2")
        assertEquals("frame-2", cache.lastFor(reader, 3))
    }

    @Test fun neverServesAFrameFromAnotherSource() {
        val cache = LastFrameCache<Reader, String>()
        cache.remember(Reader(), 0, "old-vd")
        assertNull(cache.lastFor(Reader(), 0)) // the VD was recreated with a new reader
    }

    @Test fun aSurfaceSwitchInvalidatesTheFrame() {
        val cache = LastFrameCache<Reader, String>()
        val reader = Reader()
        cache.remember(reader, 3, "before-live-preview")
        // Live preview shown and left again: the same reader, a later generation.
        assertNull(cache.lastFor(reader, 5))
    }

    @Test fun clearDropsTheFrame() {
        val cache = LastFrameCache<Reader, String>()
        val reader = Reader()
        cache.remember(reader, 0, "frame")
        cache.clear()
        assertNull(cache.lastFor(reader, 0))
    }
}
