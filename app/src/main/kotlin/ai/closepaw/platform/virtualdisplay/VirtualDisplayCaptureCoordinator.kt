package ai.closepaw.platform.virtualdisplay

import android.graphics.Bitmap
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import ai.closepaw.model.PerceptionElement
import ai.closepaw.model.ScreenSnapshot
import ai.closepaw.perception.Perceptor
import ai.closepaw.platform.boundedCallback
import ai.closepaw.trace.A11yTreeDumper
import ai.closepaw.trace.TraceJson
import ai.closepaw.trace.TraceRecorder
import ai.closepaw.util.recycleCompat
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/** Captures a11y tree and screenshots for the virtual display. */
internal class VirtualDisplayCaptureCoordinator(
        private val config: VirtualDisplayConfig,
        private val windowAccessor: VirtualDisplayWindowAccessor,
        private val imageReaderProvider: () -> ImageReader?,
        private val surfaceController: VirtualDisplaySurfaceController,
        private val switchToImageReader: () -> Unit,
        private val screenshotProcessor: VirtualDisplayScreenshotProcessor,
        private val traceRecorder: TraceRecorder
) {
        companion object {
                private const val TAG = "VDCaptureCoordinator"
                private const val PIXEL_COPY_MAX_FAILURES = 2
                private const val PIXEL_COPY_TIMEOUT_MS = 3_000L
        }

        @Volatile private var pixelCopyFailCount = 0

        fun onLivePreviewActivated() {
                pixelCopyFailCount = 0
        }

        suspend fun captureA11yTree(): List<PerceptionElement> {
                return captureA11yTreeWithArtifacts().elements
        }

        data class A11yCaptureResult(
                val elements: List<PerceptionElement>,
                val rawTreeArtifactPath: String?,
                val sanitizedTreeArtifactPath: String?,
                val failure: String? = null,
        )

        suspend fun captureA11yTreeWithArtifacts(): A11yCaptureResult {
                // Window/root collection requires Main (accessibility service IPC)
                val roots = withContext(Dispatchers.Main) {
                        windowAccessor.getRootsOnDisplay()
                }
                if (roots.isEmpty()) {
                        return A11yCaptureResult(emptyList(), null, null, failure = "no accessibility roots on display")
                }
                try {
                        // Perception and serialization run off Main to avoid blocking
                        // the service/viewer main thread during large-tree processing
                        return withContext(Dispatchers.Default) {
                                val rawTreePath = if (traceRecorder.enabled) {
                                        val dump = roots.map { A11yTreeDumper.dump(it) }
                                        val json = TraceJson.instance.encodeToString(dump)
                                        traceRecorder.storeText(
                                                kind = "raw_a11y_tree",
                                                filenameHint = "raw_${System.currentTimeMillis()}.json",
                                                content = json,
                                                mimeType = "application/json"
                                        )?.path
                                } else null

                                val snapshot = Perceptor.snapshot(roots, config.width, config.height)

                                val sanitizedTreePath = if (traceRecorder.enabled) {
                                        val json = Perceptor.toPromptJson(snapshot)
                                        traceRecorder.storeText(
                                                kind = "sanitized_a11y_tree",
                                                filenameHint = "sanitized_${snapshot.timestamp}.json",
                                                content = json,
                                                mimeType = "application/json"
                                        )?.path
                                } else null

                                A11yCaptureResult(
                                        elements = snapshot.elements,
                                        rawTreeArtifactPath = rawTreePath,
                                        sanitizedTreeArtifactPath = sanitizedTreePath
                                )
                        }
                } catch (e: CancellationException) {
                        throw e // Never swallow coroutine cancellation
                } catch (e: Exception) {
                        Log.w(TAG, "Perceptor.snapshot failed", e)
                        return A11yCaptureResult(emptyList(), null, null, failure = "perception failed: ${e.javaClass.simpleName}")
                } finally {
                        roots.forEach { it.recycleCompat() }
                }
        }

        suspend fun captureScreenshot(): VDScreenshotCapture? {
                return try {
                        when (surfaceController.mode()) {
                                VirtualDisplaySurfaceMode.IMAGE_READER -> captureFromImageReader()
                                VirtualDisplaySurfaceMode.LIVE_PREVIEW -> captureFromPixelCopy()
                        }
                } catch (failure: VirtualDisplaySurfaceSwitchFailure) {
                        Log.w(TAG, "ImageReader fallback failed", failure)
                        null
                }
        }

        /** Last JPEG per ImageReader; see [LastFrameCache] (judgment item 2 (b)). */
        private val lastFrame = LastFrameCache<ImageReader, VDScreenshotCapture>()

        /** Serializes acquire + encode + remember: a newer frame is never replaced by an older one. */
        private val imageReaderCapture = Mutex()

        private suspend fun captureFromImageReader(): VDScreenshotCapture? {
                val reader = imageReaderProvider() ?: return null

                return imageReaderCapture.withLock { withContext(Dispatchers.Default) {
                        // Read before acquiring: a surface switch after this only makes the key stale.
                        val generation = surfaceController.generation
                        val image =
                                try {
                                        reader.acquireLatestImage()
                                } catch (e: Exception) {
                                        Log.w(TAG, "acquireLatestImage failed", e)
                                        return@withContext null
                                }
                        // No new frame since the last acquire: the display is unchanged, so the
                        // last frame of this same reader and surface generation is the current
                        // screen. Not re-traced.
                        if (image == null) {
                                // Checked and retrieved atomically with respect to surface switches:
                                // a switch racing this capture changes the generation and serves nothing.
                                return@withContext surfaceController.atGeneration(generation) {
                                        lastFrame.lastFor(reader, generation)?.copy(tracePath = null)
                                }
                        }

                        try {
                                val plane = image.planes[0]
                                val pixelStride = plane.pixelStride
                                if (pixelStride == 0) return@withContext null
                                val rowStride = plane.rowStride
                                val rowPadding = rowStride - pixelStride * image.width

                                val bitmap =
                                        Bitmap.createBitmap(
                                                image.width + rowPadding / pixelStride,
                                                image.height,
                                                Bitmap.Config.ARGB_8888
                                        )
                                bitmap.copyPixelsFromBuffer(plane.buffer)

                                val cropped =
                                        if (bitmap.width > config.width) {
                                                Bitmap.createBitmap(
                                                                bitmap,
                                                                0,
                                                                0,
                                                                config.width,
                                                                config.height
                                                        )
                                                        .also {
                                                                if (it !== bitmap) bitmap.recycle()
                                                        }
                                        } else {
                                                bitmap
                                        }

                                screenshotProcessor.toScreenImage(cropped)?.also {
                                        // Only a frame from an unchanged surface may be reused later.
                                        surfaceController.atGeneration(generation) {
                                                lastFrame.remember(reader, generation, it)
                                        }
                                }
                        } finally {
                                image.close()
                        }
                } }
        }

        private suspend fun captureFromPixelCopy(): VDScreenshotCapture? {
                val sv = surfaceController.liveSurfaceView()
                if (sv == null || !sv.holder.surface.isValid) {
                        Log.w(TAG, "PixelCopy: no valid SurfaceView, falling back to ImageReader")
                        switchToImageReader()
                        return captureFromImageReader()
                }

                val bitmap = Bitmap.createBitmap(config.width, config.height, Bitmap.Config.ARGB_8888)

                val result =
                        withContext(Dispatchers.Main) {
                                boundedCallback(
                                        timeoutMs = PIXEL_COPY_TIMEOUT_MS,
                                        label = "PixelCopy"
                                        // No onCancel: PixelCopy has no cancellation API and may still
                                        // be writing to the bitmap. Let GC reclaim it after the
                                        // framework callback fires (or is silently dropped).
                                ) { cont ->
                                        PixelCopy.request(
                                                sv,
                                                bitmap,
                                                { copyResult -> cont.resume(copyResult) },
                                                Handler(Looper.getMainLooper())
                                        )
                                }
                        }

                if (result == null) {
                        // Timeout: PixelCopy may still be writing to the bitmap.
                        // Do NOT recycle — let GC reclaim it after the framework finishes.
                        pixelCopyFailCount++
                        Log.w(TAG, "PixelCopy timed out (failCount=$pixelCopyFailCount)")
                        if (pixelCopyFailCount >= PIXEL_COPY_MAX_FAILURES) {
                                Log.w(
                                        TAG,
                                        "PixelCopy failed $pixelCopyFailCount times, reverting to ImageReader"
                                )
                                switchToImageReader()
                        }
                        return captureFromImageReader()
                }

                if (result != PixelCopy.SUCCESS) {
                        // Explicit failure: callback already fired, safe to recycle.
                        bitmap.recycle()
                        pixelCopyFailCount++
                        Log.w(TAG, "PixelCopy failed (result=$result, failCount=$pixelCopyFailCount)")
                        if (pixelCopyFailCount >= PIXEL_COPY_MAX_FAILURES) {
                                Log.w(
                                        TAG,
                                        "PixelCopy failed $pixelCopyFailCount times, reverting to ImageReader"
                                )
                                switchToImageReader()
                        }
                        return captureFromImageReader()
                }

                pixelCopyFailCount = 0
                return withContext(Dispatchers.Default) {
                        screenshotProcessor.toScreenImage(bitmap)
                }
        }
}
