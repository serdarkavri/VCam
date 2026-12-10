package app.grapheneos.camera.capturer

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import app.grapheneos.camera.R
import com.vcam.photon.PhotonEngine
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val TAG = "NightCapturer"
private const val BURST_FRAMES = 8

/**
 * Night mode on cameras without a vendor night extension: a burst of RAW frames, merged by the
 * PhotonCamera engine into one JPEG, which then goes through the usual [ImageSaver].
 */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class NightCapturer(private val capturer: ImageCapturer) {

    /** Sensor metadata of recent frames, which the camera delivers apart from the images. */
    class CaptureResults : CameraCaptureSession.CaptureCallback() {
        private val lock = ReentrantLock()
        private val arrived = lock.newCondition()
        private val results = object : LinkedHashMap<Long, TotalCaptureResult>() {
            // Preview frames land here too, so keep several seconds' worth
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, TotalCaptureResult>?) =
                size > 256
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            lock.withLock {
                results[timestamp] = result
                arrived.signalAll()
            }
        }

        fun await(timestamp: Long): TotalCaptureResult? = lock.withLock {
            var remaining = TimeUnit.SECONDS.toNanos(3)
            while (results[timestamp] == null && remaining > 0) {
                remaining = arrived.awaitNanos(remaining)
            }
            results[timestamp]
        }
    }

    private class Shot(
        val imageCapture: ImageCapture,
        val saver: ImageSaver,
        val cameraId: String,
        val characteristics: CameraCharacteristics,
    ) {
        val frames = ArrayList<PhotonEngine.Frame>()
        var rotationDegrees = 0

        fun release() = frames.forEach { it.release() }
    }

    private val activity = capturer.mActivity
    private val mainExecutor = activity.mainExecutor

    var isProcessing = false
        private set

    fun capture(imageCapture: ImageCapture, saver: ImageSaver) {
        val camera = capturer.camConfig.camera ?: return

        val shot = try {
            PhotonEngine.init(activity)
            Shot(
                imageCapture,
                saver,
                Camera2CameraInfo.from(camera.cameraInfo).cameraId,
                Camera2Interop.getCameraCharacteristics(camera.cameraInfo),
            )
        } catch (e: Throwable) {
            capturer.onCaptureError(
                ImageCaptureException(ImageCapture.ERROR_UNKNOWN, "Photon engine failed to start", e)
            )
            return
        }

        imageCapture.flashMode = ImageCapture.FLASH_MODE_OFF
        activity.showMessage(R.string.night_hold_still)

        // RAW frames ignore digital zoom, so show what will really be captured
        camera.cameraControl.setZoomRatio(1f).addListener({ takeFrame(shot) }, mainExecutor)
    }

    private fun takeFrame(shot: Shot) {
        if (shot.saver.isCancelled) {
            shot.release()
            return
        }

        shot.imageCapture.takePicture(
            ImageSaver.imageCaptureCallbackExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rotation = image.imageInfo.rotationDegrees
                    val copy = runCatching {
                        image.use {
                            val plane = it.planes[0]
                            PhotonEngine.copyFrame(
                                shot.characteristics, plane.buffer, it.width, it.height,
                                plane.rowStride, it.imageInfo.timestamp,
                            )
                        }
                    }
                    mainExecutor.execute { onFrame(shot, copy, rotation) }
                }

                override fun onError(exception: ImageCaptureException) {
                    mainExecutor.execute {
                        shot.release()
                        if (!shot.saver.isCancelled) capturer.onCaptureError(exception)
                    }
                }
            }
        )
    }

    private fun onFrame(shot: Shot, copy: Result<PhotonEngine.Frame>, rotation: Int) {
        val frame = copy.getOrElse {
            shot.release()
            capturer.onCaptureError(
                ImageCaptureException(ImageCapture.ERROR_UNKNOWN, "Unable to copy a RAW frame", it)
            )
            return
        }
        shot.frames.add(frame)
        shot.rotationDegrees = rotation

        when {
            shot.saver.isCancelled -> shot.release()
            shot.frames.size < BURST_FRAMES -> takeFrame(shot)
            else -> process(shot)
        }
    }

    private fun process(shot: Shot) {
        isProcessing = true
        capturer.onCaptureSuccess()
        activity.showMessage(R.string.night_processing)

        val cacheDir = File(activity.applicationContext.cacheDir, "night")

        processingExecutor.execute {
            try {
                check(PhotonEngine.awaitReady()) { "Vulkan pipelines are unavailable" }

                val results = shot.frames.map { frame ->
                    val result = checkNotNull(captureResults.await(frame.timestampNs())) {
                        "No sensor metadata for frame ${frame.timestampNs()}"
                    }
                    frame.setExposure(
                        checkNotNull(result.get(CaptureResult.SENSOR_EXPOSURE_TIME)),
                        checkNotNull(result.get(CaptureResult.SENSOR_SENSITIVITY)),
                    )
                    result
                }

                cacheDir.mkdirs()
                val jpeg = PhotonEngine.process(
                    PhotonEngine.Burst(
                        shot.cameraId, shot.characteristics, results.first(),
                        shot.rotationDegrees, shot.frames,
                    ),
                    File(cacheDir, "night_${System.currentTimeMillis()}"),
                )
                val bytes = jpeg.readBytes()
                jpeg.delete()
                shot.saver.saveRenderedJpeg(bytes)
            } catch (e: Throwable) {
                // The engine logs its own failures instead of throwing them
                val failure = RuntimeException("${e.message}\n\n${recentLog()}", e)
                mainExecutor.execute { capturer.onNightProcessingError(failure) }
            } finally {
                shot.release()
                mainExecutor.execute { isProcessing = false }
            }
        }
    }

    // An app can only read its own process's log
    private fun recentLog(): String = try {
        Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "60", "*:W"))
            .inputStream.bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        Log.w(TAG, "unable to read the log", e)
        ""
    }

    companion object {
        val captureResults = CaptureResults()

        // One at a time for the whole process: the engine keeps its state in statics
        private val processingExecutor = Executors.newSingleThreadExecutor()
    }
}
