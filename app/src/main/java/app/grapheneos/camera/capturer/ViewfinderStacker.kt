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
 * averaged by libvcamstack (app/src/main/cpp), which then sharpens the luma alone and turns and
 * mirrors the pixels, and the result is saved as a JPEG through [ImageSaver.saveRenderedJpeg].
 *
 * Exposure and white balance are locked while the frames are taken, and the camera's noise
 * reduction is turned down (see CamConfig.applyColorSettings): merging removes the noise and
 * keeps the fine texture the camera's own noise reduction smears in low light.
 */
class ViewfinderStacker(private val capturer: ImageCapturer) : ImageAnalysis.Analyzer {

    private class Shot(val saver: ImageSaver, val mirror: Boolean) {
        // Set once the exposure and white balance lock is on its way to the camera
        @Volatile
        var armed = false

        val shutterNs = SystemClock.elapsedRealtimeNanos()

        // The rest is used on the executor only
        var skip = SKIP_AFTER_LOCK
        var handle = 0L
        var frames = 0
        var width = 0
        var height = 0
        var rotation = 0
        var startNs = 0L
        // Time spent in libvcamstack, aligning and merging, then sharpening and turning
        var mergeNs = 0L
        // Per frame: shift, merged share in per mille and luma noise in tenths, for the shot's
        // log line
        val report = IntArray(4)
        val shifts = StringBuilder()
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
            shot.handle = VStackNative.create(
                image.width, image.height, FULL_WEIGHT_DIFF, ZERO_WEIGHT_DIFF,
                SHARPEN_AMOUNT, SHARPEN_THRESHOLD, SHARPEN_LIMIT,
            )
            if (shot.handle == 0L) {
                throw OutOfMemoryError("No memory to stack ${image.width}x${image.height}")
            }
            shot.startNs = SystemClock.elapsedRealtimeNanos()
        } else if (image.width != shot.width || image.height != shot.height) {
            throw IllegalStateException("Frame size changed to ${image.width}x${image.height}")
        }

        val (y, u, v) = image.planes
        val startNs = SystemClock.elapsedRealtimeNanos()
        val added = VStackNative.add(
            shot.handle,
            y.buffer, y.rowStride, y.pixelStride,
            u.buffer, u.rowStride, u.pixelStride,
            v.buffer, v.rowStride, v.pixelStride,
            shot.report,
        )
        shot.mergeNs += SystemClock.elapsedRealtimeNanos() - startNs
        if (!added) {
            throw IllegalStateException(
                "Unreadable frame: strides y ${y.rowStride}/${y.pixelStride}, " +
                        "u ${u.rowStride}/${u.pixelStride}, v ${v.rowStride}/${v.pixelStride}"
            )
        }
        val report = shot.report
        shot.shifts.append(if (shot.frames == 0) "" else " ")
            .append(report[0]).append(',').append(report[1])
            .append('/').append(report[2] / 10).append('%')
            .append('/').append(report[3] / 10).append('.').append(report[3] % 10)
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
            val width = shot.width and 1.inv()
            val height = shot.height and 1.inv()
            val turned = shot.rotation % 180 != 0
            val outWidth = if (turned) height else width
            val outHeight = if (turned) width else height
            val nv21 = ByteArray(outWidth * outHeight * 3 / 2)
            val finishNs = SystemClock.elapsedRealtimeNanos()
            if (!VStackNative.finishNv21(shot.handle, shot.rotation, shot.mirror, nv21)) {
                throw IllegalStateException("Merging the frames failed")
            }
            shot.mergeNs += SystemClock.elapsedRealtimeNanos() - finishNs
            release(shot)

            // Encoded once here; saveRenderedJpeg only adds EXIF, it neither scales nor
            // re-encodes
            val jpegNs = SystemClock.elapsedRealtimeNanos()
            val jpeg = ByteArrayOutputStream(outWidth * outHeight / 4)
            val encoded = YuvImage(nv21, ImageFormat.NV21, outWidth, outHeight, null)
                .compressToJpeg(Rect(0, 0, outWidth, outHeight), JPEG_QUALITY, jpeg)
            if (!encoded) throw IllegalStateException("JPEG encoding failed")

            Log.i(TAG, "${shot.width}x${shot.height}, ${shot.frames} frames, " +
                    "shift/merged ${shot.shifts}, " +
                    "shutterMs ${(shot.startNs - shot.shutterNs) / 1_000_000}, " +
                    "captureMs $captureMs, mergeMs ${shot.mergeNs / 1_000_000}, " +
                    "jpegMs ${(SystemClock.elapsedRealtimeNanos() - jpegNs) / 1_000_000}, " +
                    "out ${outWidth}x$outHeight q$JPEG_QUALITY, rotation ${shot.rotation}, " +
                    "mirror ${shot.mirror}")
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

        // Frames merged into one photo, at most 15 (libvcamstack's limit). The camera's noise
        // reduction is down while they are taken, so they carry the denoising; few frames keep
        // the time the phone has to be held still short.
        const val FRAME_COUNT = 6
        // A frame's luma sample within FULL_WEIGHT_DIFF of the reference merges fully, one
        // ZERO_WEIGHT_DIFF or more away (motion, a slightly misplaced fine edge) not at all, and
        // in between with a weight falling in a straight line. Both are the least: libvcamstack
        // raises them with the frame's noise.
        const val FULL_WEIGHT_DIFF = 6
        const val ZERO_WEIGHT_DIFF = 18
        // Unsharp mask on the merged luma only (chroma, and so colour, is left as previewed):
        // strength, the difference left alone so flat areas stay smooth (more where noise is
        // left after merging), and the most a pixel may change, which keeps edges free of
        // halos
        const val SHARPEN_AMOUNT = 0.35f
        const val SHARPEN_THRESHOLD = 3
        const val SHARPEN_LIMIT = 18
        // Frames dropped after the lock request, which were exposed before it applied. They
        // also let the shake of the tap on the shutter settle.
        const val SKIP_AFTER_LOCK = 2
        const val JPEG_QUALITY = 97
        private const val TIMEOUT_MS = 4000L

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
    external fun create(
        width: Int, height: Int, fullWeightDiff: Int, zeroWeightDiff: Int,
        sharpenAmount: Float, sharpenThreshold: Int, sharpenLimit: Int,
    ): Long

    @JvmStatic
    external fun add(
        handle: Long,
        y: ByteBuffer, yRowStride: Int, yPixelStride: Int,
        u: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        v: ByteBuffer, vRowStride: Int, vPixelStride: Int,
        report: IntArray,
    ): Boolean

    @JvmStatic
    external fun finishNv21(handle: Long, rotation: Int, mirror: Boolean, out: ByteArray): Boolean

    @JvmStatic
    external fun release(handle: Long)
}
