package app.grapheneos.camera.capturer

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Viewfinder mode: the photo is made from the viewfinder's own frames, so it keeps the colour and
 * tone shown on screen. A few consecutive frames of the ImageAnalysis stream are aligned and
 * averaged by libvcamstack (app/src/main/cpp), which also turns and mirrors the pixels, and the
 * result is saved as a JPEG through [ImageSaver.saveRenderedJpeg].
 *
 * Exposure and white balance are locked while the frames are taken.
 */
class ViewfinderStacker(private val capturer: ImageCapturer) : ImageAnalysis.Analyzer {

    private class Shot(val saver: ImageSaver, val mirror: Boolean) {
        // Set once the exposure and white balance lock is on its way to the camera
        @Volatile
        var armed = false

        // The rest is used on the executor only
        var skip = SKIP_AFTER_LOCK
        var handle = 0L
        var frames = 0
        var width = 0
        var height = 0
        var rotation = 0
        var startNs = 0L
    }

    private val camConfig get() = capturer.camConfig
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Frames, native buffers and encoding share this thread, so a release queued behind a frame
     * waits for it.
     */
    val executor: ExecutorService = Executors.newSingleThreadExecutor()

    private val current = AtomicReference<Shot?>(null)

    private val timeout = Runnable {
        current.get()?.let { fail(it, TimeoutException("No viewfinder frames arrived")) }
    }

    /** Whether frames are being taken. */
    val isBusy: Boolean
        get() = current.get() != null

    /** Main thread. */
    fun capture(saver: ImageSaver) {
        val shot = Shot(
            saver,
            mirror = camConfig.lensFacing == CameraSelector.LENS_FACING_FRONT &&
                    camConfig.saveImageAsPreviewed,
        )
        saver.software = SOFTWARE
        current.set(shot)
        mainHandler.postDelayed(timeout, TIMEOUT_MS)

        val lock = camConfig.setCaptureLock(true)
        if (lock == null) {
            shot.armed = true
        } else {
            // Frames still in flight were exposed before the lock; SKIP_AFTER_LOCK drops them
            lock.addListener({ shot.armed = true }, executor)
        }
    }

    /** Main thread. Gives up the frames of a shot still being taken and unlocks the camera. */
    fun cancel() {
        val shot = current.getAndSet(null) ?: return
        mainHandler.removeCallbacks(timeout)
        executor.execute { release(shot) }
        camConfig.setCaptureLock(false)
    }

    override fun analyze(image: ImageProxy) {
        var shot: Shot? = null
        var done = false
        try {
            // Nothing else runs while no photo is being taken, so the stream never stalls
            shot = current.get() ?: return
            if (!shot.armed) return
            if (shot.skip > 0) {
                shot.skip--
                return
            }
            done = add(shot, image)
        } catch (e: Throwable) {
            shot?.let { fail(it, e) }
        } finally {
            image.close()
        }
        if (done) finish(shot!!)
    }

    private fun add(shot: Shot, image: ImageProxy): Boolean {
        if (shot.handle == 0L) {
            shot.width = image.width
            shot.height = image.height
            shot.rotation = image.imageInfo.rotationDegrees
            shot.handle = VStackNative.create(image.width, image.height, GHOST_THRESHOLD)
            if (shot.handle == 0L) {
                throw OutOfMemoryError("No memory to stack ${image.width}x${image.height}")
            }
            shot.startNs = SystemClock.elapsedRealtimeNanos()
            Log.i(TAG, "stacking ${image.width}x${image.height}, rotation ${shot.rotation}, " +
                    "mirror ${shot.mirror}")
        } else if (image.width != shot.width || image.height != shot.height) {
            throw IllegalStateException("Frame size changed to ${image.width}x${image.height}")
        }

        val (y, u, v) = image.planes
        val merged = VStackNative.add(
            shot.handle,
            y.buffer, y.rowStride, y.pixelStride,
            u.buffer, u.rowStride, u.pixelStride,
            v.buffer, v.rowStride, v.pixelStride,
        )
        if (merged < 0) {
            throw IllegalStateException(
                "Unreadable frame: strides y ${y.rowStride}/${y.pixelStride}, " +
                        "u ${u.rowStride}/${u.pixelStride}, v ${v.rowStride}/${v.pixelStride}"
            )
        }
        shot.frames++
        return shot.frames >= FRAME_COUNT
    }

    private fun finish(shot: Shot) {
        // Cancelled meanwhile: the release queued by cancel() frees the frames
        if (!current.compareAndSet(shot, null)) return

        val captureMs = (SystemClock.elapsedRealtimeNanos() - shot.startNs) / 1_000_000
        // The frames are in: the camera may meter again and the shutter is free
        mainHandler.post {
            mainHandler.removeCallbacks(timeout)
            camConfig.setCaptureLock(false)
            if (!shot.saver.isCancelled) capturer.onCaptureSuccess()
        }

        try {
            val startNs = SystemClock.elapsedRealtimeNanos()
            val width = shot.width and 1.inv()
            val height = shot.height and 1.inv()
            val turned = shot.rotation % 180 != 0
            val outWidth = if (turned) height else width
            val outHeight = if (turned) width else height
            val nv21 = ByteArray(outWidth * outHeight * 3 / 2)
            if (!VStackNative.finishNv21(shot.handle, shot.rotation, shot.mirror, nv21)) {
                throw IllegalStateException("Merging the frames failed")
            }
            release(shot)

            val jpeg = ByteArrayOutputStream(outWidth * outHeight / 4)
            val encoded = YuvImage(nv21, ImageFormat.NV21, outWidth, outHeight, null)
                .compressToJpeg(Rect(0, 0, outWidth, outHeight), JPEG_QUALITY, jpeg)
            if (!encoded) throw IllegalStateException("JPEG encoding failed")

            Log.i(TAG, "${shot.frames} frames in $captureMs ms, ${outWidth}x$outHeight JPEG in " +
                    "${(SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000} ms")
            shot.saver.saveRenderedJpeg(jpeg.toByteArray())
        } catch (e: Throwable) {
            release(shot)
            mainHandler.post { capturer.onNightProcessingError(e) }
        }
    }

    // Any thread
    private fun fail(shot: Shot, e: Throwable) {
        if (!current.compareAndSet(shot, null)) return
        executor.execute { release(shot) }
        mainHandler.post {
            mainHandler.removeCallbacks(timeout)
            camConfig.setCaptureLock(false)
            if (!shot.saver.isCancelled) {
                capturer.onCaptureError(
                    ImageCaptureException(
                        ImageCapture.ERROR_UNKNOWN, "Viewfinder stacking failed", e
                    )
                )
            }
        }
    }

    // Executor only
    private fun release(shot: Shot) {
        if (shot.handle != 0L) {
            VStackNative.release(shot.handle)
            shot.handle = 0L
        }
    }

    companion object {
        private const val TAG = "ViewfinderStacker"
        private const val SOFTWARE = "Vcam Viewfinder"

        const val FRAME_COUNT = 5
        // Luma difference from the reference above which a pixel is left out as motion
        const val GHOST_THRESHOLD = 22
        // Frames dropped after the lock request, which were exposed before it applied
        const val SKIP_AFTER_LOCK = 2
        const val JPEG_QUALITY = 97
        private const val TIMEOUT_MS = 4000L

        // 4:3 and 16:9 frame sizes asked of the analysis stream; it falls back below, then above
        const val TARGET_WIDTH_4_3 = 4000
        const val TARGET_HEIGHT_4_3 = 3000
        const val TARGET_WIDTH_16_9 = 3840
        const val TARGET_HEIGHT_16_9 = 2160

        /** False when libvcamstack is not built for this ABI; the mode is then not offered. */
        val isAvailable: Boolean
            get() = VStackNative.isLoaded
    }
}

/** JNI entry points of libvcamstack (app/src/main/cpp/vstack_jni.cpp). */
internal object VStackNative {
    val isLoaded: Boolean = try {
        System.loadLibrary("vcamstack")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.e("ViewfinderStacker", "libvcamstack is missing", e)
        false
    }

    @JvmStatic
    external fun create(width: Int, height: Int, threshold: Int): Long

    @JvmStatic
    external fun add(
        handle: Long,
        y: ByteBuffer, yRowStride: Int, yPixelStride: Int,
        u: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        v: ByteBuffer, vRowStride: Int, vPixelStride: Int,
    ): Int

    @JvmStatic
    external fun finishNv21(handle: Long, rotation: Int, mirror: Boolean, out: ByteArray): Boolean

    @JvmStatic
    external fun release(handle: Long)
}
