package ai.closepaw.platform.virtualdisplay

/**
 * Keeps the last successfully captured frame per frame source (compared by identity).
 *
 * `ImageReader.acquireLatestImage()` returns null when no new frame arrived since the previous
 * acquire, i.e. the virtual display has not changed. Without a cache, a second observe on a static
 * screen loses its image ("imageOmitted: unavailable", judgment item 2 (b), 2026-11-28). The last
 * frame is the current screen in exactly that case. A different source (the VD was recreated)
 * never reuses an old frame. Pure JVM.
 */
internal class LastFrameCache<S : Any, F : Any> {
    @Volatile private var entry: Pair<S, F>? = null

    fun remember(source: S, frame: F) {
        entry = source to frame
    }

    /** The last frame of [source], or null if none or it came from a different source. */
    fun lastFor(source: S): F? = entry?.takeIf { it.first === source }?.second

    fun clear() {
        entry = null
    }
}
