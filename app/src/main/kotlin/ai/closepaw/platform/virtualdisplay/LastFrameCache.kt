package ai.closepaw.platform.virtualdisplay

/**
 * Keeps the last successfully captured frame per frame source (compared by identity) and surface
 * generation.
 *
 * `ImageReader.acquireLatestImage()` returns null when no new frame arrived since the previous
 * acquire, i.e. the virtual display has not changed. Without a cache, a second observe on a static
 * screen loses its image ("imageOmitted: unavailable", judgment item 2 (b), 2026-11-28). The last
 * frame is the current screen in exactly that case. A different source (the VD was recreated) or
 * a different surface generation (live preview was shown in between, so the reader missed frames)
 * never reuses an old frame. Callers must serialize acquire + remember so an older frame cannot
 * overwrite a newer one. Pure JVM.
 */
internal class LastFrameCache<S : Any, F : Any> {
    private data class Entry<S, F>(val source: S, val generation: Long, val frame: F)

    @Volatile private var entry: Entry<S, F>? = null

    fun remember(source: S, generation: Long, frame: F) {
        entry = Entry(source, generation, frame)
    }

    /** The last frame of [source] at [generation], or null if none or anything changed. */
    fun lastFor(source: S, generation: Long): F? =
        entry?.takeIf { it.source === source && it.generation == generation }?.frame

    fun clear() {
        entry = null
    }
}
