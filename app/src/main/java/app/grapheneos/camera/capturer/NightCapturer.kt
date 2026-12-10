package app.grapheneos.camera.capturer

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import app.grapheneos.camera.R
import com.vcam.photon.PhotonEngine
import java.io.File
import java.util.concurrent.Executors

private const val TAG = "NightCapturer"
// What PhotonCamera shoots by default
private const val BURST_FRAMES = 15
// How long CameraX gets to close the camera before the burst gives up
private const val CAMERA_RELEASE_TIMEOUT_MS = 3_000L
// What a shot costs on the S25 Ultra besides the frames: taking the camera from CameraX, letting it
// settle and bringing the preview back
private const val CAMERA_SWAP_MS = 3_000L
// A frame takes at least this long however short its exposure is
private const val SHORTEST_FRAME_NS = 33_000_000L

/**
 * Night mode on cameras without a vendor night extension: a burst of RAW frames with a long
 * shutter, merged by the PhotonCamera engine into one JPEG, which then goes through the usual
 * [ImageSaver]. The burst takes the camera away from CameraX for a moment, see [NightBurst].
 */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class NightCapturer(private val capturer: ImageCapturer) {

    /** The latest frame of the bound camera, preview included. It says where the lens is focused. */
    class LastResult : CameraCaptureSession.CaptureCallback() {
        @Volatile
        var value: TotalCaptureResult? = null
            private set

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            value = result
        }
    }

    private class Shot(
        val saver: ImageSaver,
        val cameraId: String,
        val characteristics: CameraCharacteristics,
        val rawSize: Size,
        val rotationDegrees: Int,
        val focusDistance: Float?,
    )

    private val activity = capturer.mActivity
    private val mainExecutor = activity.mainExecutor
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraManager = activity.getSystemService(CameraManager::class.java)

    // The shot being taken, from the shutter press until its frames are in. Main thread only.
    private var pending: Shot? = null
    private var burst: NightBurst? = null
    private var availabilityCallback: CameraManager.AvailabilityCallback? = null
    private val releaseTimeout = Runnable {
        pending?.let { fail(it, IllegalStateException("The camera was not released")) }
    }

    var isProcessing = false
        private set

    fun capture(imageCapture: ImageCapture, saver: ImageSaver) {
        val camera = capturer.camConfig.camera ?: return

        val shot = try {
            PhotonEngine.init(activity)
            val characteristics = Camera2Interop.getCameraCharacteristics(camera.cameraInfo)
            val focusable = (characteristics.get(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
            ) ?: 0f) > 0f
            Shot(
                saver,
                Camera2CameraInfo.from(camera.cameraInfo).cameraId,
                characteristics,
                imageCapture.resolutionInfo?.resolution ?: largestRawSize(characteristics),
                camera.cameraInfo.getSensorRotationDegrees(imageCapture.targetRotation),
                lastResult.value?.get(CaptureResult.LENS_FOCUS_DISTANCE)?.takeIf { focusable },
            )
        } catch (e: Throwable) {
            capturer.onCaptureError(
                ImageCaptureException(ImageCapture.ERROR_UNKNOWN, "Photon engine failed to start", e)
            )
            return
        }

        pending = shot
        activity.showMessage(R.string.night_hold_still)
        activity.cdTimer.showRemaining(expectedWaitMs(shot.characteristics))

        // The preview freezes on this frame while the burst has the camera
        activity.updateLastFrame()
        capturer.camConfig.releaseCamera()
        shootWhenReleased(shot)
    }

    /** Gives up a shot that is still being taken and returns with the camera closed. */
    fun cancel() {
        // Not only for a pending shot: the preview may still be on its way back
        activity.cdTimer.hideRemaining()
        pending = null
        stopAwaitingRelease()
        burst?.close()
        burst = null
    }

    // From the shutter press until the preview is back, going by what the preview is metering now
    private fun expectedWaitMs(characteristics: CameraCharacteristics): Long {
        val result = lastResult.value
        val timeNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val iso = result?.get(CaptureResult.SENSOR_SENSITIVITY)
        val frameNs = if (timeNs != null && iso != null) {
            PhotonEngine.nightExposure(characteristics, timeNs, iso).timeNs
        } else {
            0L
        }
        return CAMERA_SWAP_MS + BURST_FRAMES * maxOf(frameNs, SHORTEST_FRAME_NS) / 1_000_000
    }

    private fun largestRawSize(characteristics: CameraCharacteristics): Size {
        val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.RAW_SENSOR)
        return checkNotNull(sizes?.maxByOrNull { it.width.toLong() * it.height }) {
            "The camera has no RAW output"
        }
    }

    // CameraX closes the camera some time after the unbind
    private fun shootWhenReleased(shot: Shot) {
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                if (cameraId != shot.cameraId || availabilityCallback !== this) return
                stopAwaitingRelease()
                shoot(shot)
            }
        }
        availabilityCallback = callback
        mainHandler.postDelayed(releaseTimeout, CAMERA_RELEASE_TIMEOUT_MS)
        cameraManager.registerAvailabilityCallback(callback, mainHandler)
    }

    private fun stopAwaitingRelease() {
        mainHandler.removeCallbacks(releaseTimeout)
        availabilityCallback?.let { cameraManager.unregisterAvailabilityCallback(it) }
        availabilityCallback = null
    }

    private fun shoot(shot: Shot) {
        burst = NightBurst(
            shot.cameraId,
            shot.characteristics,
            shot.rawSize,
            shot.focusDistance,
            capturer.camConfig.whiteBalance,
            BURST_FRAMES,
            onShot = { frames, result ->
                mainExecutor.execute { onShot(shot, frames, result) }
            },
            onError = { mainExecutor.execute { fail(shot, it) } },
        ).apply { start(cameraManager) }
    }

    private fun fail(shot: Shot, cause: Exception) {
        if (pending !== shot) return
        cancel()
        capturer.onCaptureError(
            ImageCaptureException(ImageCapture.ERROR_UNKNOWN, "Unable to shoot the night burst", cause)
        )
        restartPreview()
    }

    private fun restartPreview() {
        // Otherwise resuming binds the camera again
        if (activity.isStarted) capturer.camConfig.startCamera(true)
    }

    private fun onShot(shot: Shot, frames: List<PhotonEngine.Frame>, result: TotalCaptureResult) {
        if (pending !== shot || shot.saver.isCancelled) {
            frames.forEach { it.release() }
            return
        }
        pending = null
        burst = null
        isProcessing = true
        capturer.onCaptureSuccess()
        activity.showMessage(R.string.night_processing)
        // Brings the preview back while the engine works
        restartPreview()
        process(shot, frames, result)
    }

    private fun process(shot: Shot, frames: List<PhotonEngine.Frame>, result: TotalCaptureResult) {
        val cacheDir = File(activity.applicationContext.cacheDir, "night")

        processingExecutor.execute {
            try {
                check(PhotonEngine.awaitReady()) { "Vulkan pipelines are unavailable" }

                cacheDir.mkdirs()
                val jpeg = PhotonEngine.process(
                    PhotonEngine.Burst(
                        shot.cameraId, shot.characteristics, result,
                        shot.rotationDegrees, frames,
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
                frames.forEach { it.release() }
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
        val lastResult = LastResult()

        // One at a time for the whole process: the engine keeps its state in statics
        private val processingExecutor = Executors.newSingleThreadExecutor()
    }
}
