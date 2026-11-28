package ai.closepaw.platform.virtualdisplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LastFrameCacheTest {
    private class Reader

    @Test fun emptyCacheHasNoFrame() {
        assertNull(LastFrameCache<Reader, String>().lastFor(Reader()))
    }

    @Test fun reusesTheLastFrameOfTheSameSource() {
        val cache = LastFrameCache<Reader, String>()
        val reader = Reader()
        cache.remember(reader, "frame-1")
        assertEquals("frame-1", cache.lastFor(reader))
        assertEquals("frame-1", cache.lastFor(reader)) // repeated reads on a static screen
        cache.remember(reader, "frame-2")
        assertEquals("frame-2", cache.lastFor(reader))
    }

    @Test fun neverServesAFrameFromAnotherSource() {
        val cache = LastFrameCache<Reader, String>()
        cache.remember(Reader(), "old-vd")
        assertNull(cache.lastFor(Reader())) // the VD was recreated with a new reader
    }

    @Test fun clearDropsTheFrame() {
        val cache = LastFrameCache<Reader, String>()
        val reader = Reader()
        cache.remember(reader, "frame")
        cache.clear()
        assertNull(cache.lastFor(reader))
    }
}
