package app.grapheneos.camera.capturer

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.util.SizeF
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidxc.exifinterface.media.ExifInterface
import app.grapheneos.camera.CameraMode
import app.grapheneos.camera.R
import com.vcam.engine.VcamEngine
import com.vcam.photon.PhotonEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val TAG = "NightCapturer"
// What PhotonCamera shoots by default; photo mode takes fewer in good light
private const val BURST_FRAMES = 15
// How long CameraX gets to close the camera before the burst gives up
private const val CAMERA_RELEASE_TIMEOUT_MS = 3_000L
// What a shot costs on the S25 Ultra besides the frames: taking the camera from CameraX, letting it
// settle and bringing the preview back
private const val CAMERA_SWAP_MS = 3_000L
// A frame takes at least this long however short its exposure is
private const val SHORTEST_FRAME_NS = 33_000_000L
// Zoom ratio at which the Samsung HAL may move the preview to the telephoto lens
private const val MAIN_LENS_MAX_ZOOM = 2.5f
// JPEG quality of Vcam Engine photos when the photo quality setting is automatic
private const val DEFAULT_QUALITY = 95
// Space for the EXIF block added to an encoded photo
private const val EXIF_ROOM = 64 * 1024

/**
 * Night and PhotoFoto modes: a burst of RAW frames, merged by the PhotonCamera engine or by Vcam
 * Engine into one JPEG, which then goes through the usual [ImageSaver]. Night mode (on cameras without a vendor
 * night extension) uses a long shutter, PhotoFoto PhotonCamera's photo mode exposure. The burst
 * takes the camera away from CameraX for a moment, see [NightBurst].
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

    private class Lens(
        val physicalId: String?,
        val characteristics: CameraCharacteristics,
        val zoom: Float,
    )

    private class Shot(
        val saver: ImageSaver,
        val cameraId: String,
        // The lens of a logical camera the burst streams from, null for the camera as a whole
        val physicalId: String?,
        // Of that lens, when there is one
        val characteristics: CameraCharacteristics,
        val rawSize: Size,
        // Digital zoom on top of the lens
        val zoom: Float,
        val rotationDegrees: Int,
        val focusDistance: Float?,
        val style: BurstStyle,
        val bracketing: Boolean,
        // Takes the camera from CameraX at once and meters less
        val lowLatency: Boolean,
        // The preview's exposure time and ISO, when it is on the lens the burst uses
        val previewExposure: Pair<Long, Int>?,
        // Vcam's own white balance from the frames
        val ownWhiteBalance: Boolean,
        // Developed by Vcam Engine instead of PhotonCamera
        val vcam: Boolean,
    ) {
        // A low latency shot falls back to waiting for CameraX once
        var retried = false
        // What the viewfinder showed at the shutter press, for VCam Engine+
        var viewfinder: IntArray? = null
    }

    private val activity = capturer.mActivity
    private val mainExecutor = activity.mainExecutor
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraManager = activity.getSystemService(CameraManager::class.java)

    // The shot being taken, from the shutter press until its frames are in. Main thread only.
    private var pending: Shot? = null
    private var burst: NightBurst<*>? = null
    private var availabilityCallback: CameraManager.AvailabilityCallback? = null
    private val releaseTimeout = Runnable {
        pending?.let { fail(it, IllegalStateException("The camera was not released")) }
    }

    var isProcessing = false
        private set

    fun capture(imageCapture: ImageCapture, saver: ImageSaver) {
        val camera = capturer.camConfig.camera ?: return

        val vcam = capturer.camConfig.useVcamEngine
        val shot = try {
            if (!vcam) PhotonEngine.init(activity)
            val logical = Camera2Interop.getCameraCharacteristics(camera.cameraInfo)
            val zoom = camera.cameraInfo.zoomState.value?.zoomRatio ?: 1f
            val lens = if (capturer.camConfig.currentMode == CameraMode.PHOTOFOTO) {
                pickLens(logical, zoom)
            } else {
                Lens(null, logical, 1f)
            }
            val characteristics = lens.characteristics
            val focusable = (characteristics.get(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
            ) ?: 0f) > 0f
            val preview = lastResult.value
            // The preview's focus is only of use on the lens the preview is on
            val previewLens = preview?.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            val sameLens = lens.physicalId == null || lens.physicalId == previewLens
            val lowLatency = capturer.camConfig.photonLowLatency
            val previewZoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                preview?.get(CaptureResult.CONTROL_ZOOM_RATIO)
            } else {
                null
            }
            // Through the logical camera the burst gets the main lens; the preview is on it
            // between 1x and the telephoto lens
            val meteredOnLens = if (lens.physicalId != null) {
                lens.physicalId == previewLens
            } else {
                logical.physicalCameraIds.isEmpty() ||
                        previewZoom != null && previewZoom >= 1f && previewZoom < MAIN_LENS_MAX_ZOOM
            }
            val previewTimeNs = preview?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val previewIso = preview?.get(CaptureResult.SENSOR_SENSITIVITY)
            Shot(
                saver,
                Camera2CameraInfo.from(camera.cameraInfo).cameraId,
                lens.physicalId,
                characteristics,
                if (lens.physicalId == null) {
                    imageCapture.resolutionInfo?.resolution ?: largestRawSize(characteristics)
                } else {
                    largestRawSize(characteristics)
                },
                lens.zoom,
                camera.cameraInfo.getSensorRotationDegrees(imageCapture.targetRotation),
                preview?.get(CaptureResult.LENS_FOCUS_DISTANCE)?.takeIf { focusable && sameLens },
                if (capturer.camConfig.currentMode == CameraMode.PHOTOFOTO) {
                    BurstStyle.PHOTO
                } else {
                    BurstStyle.NIGHT
                },
                // Vcam Engine merges frames of one exposure only
                !vcam && capturer.camConfig.currentMode == CameraMode.PHOTOFOTO &&
                        capturer.camConfig.photofotoHdr,
                lowLatency = lowLatency,
                previewExposure = if (
                    lowLatency && meteredOnLens && previewTimeNs != null && previewIso != null
                ) {
                    Pair(previewTimeNs, previewIso)
                } else {
                    null
                },
                ownWhiteBalance = capturer.camConfig.vcamWhiteBalance &&
                        capturer.camConfig.whiteBalance == CaptureRequest.CONTROL_AWB_MODE_AUTO,
                vcam = vcam,
            )
        } catch (e: Throwable) {
            capturer.onCaptureError(
                ImageCaptureException(
                    ImageCapture.ERROR_UNKNOWN,
                    if (vcam) "Vcam Engine failed to start" else "Photon engine failed to start",
                    e,
                )
            )
            return
        }

        pending = shot
        activity.showMessage(
            if (shot.style == BurstStyle.NIGHT) R.string.night_hold_still else R.string.hold_still
        )
        activity.cdTimer.showRemaining(expectedWaitMs(shot))

        // The preview freezes on this frame while the burst has the camera
        activity.updateLastFrame()
        if (shot.vcam && capturer.camConfig.vcamPlusEnabled) {
            shot.viewfinder = activity.viewfinderPixels()
        }
        activity.startBurstAnimation()
        capturer.camConfig.releaseCamera()
        if (shot.lowLatency) {
            // CameraX keeps the camera open for a second after the unbind, in case it is bound
            // again. Opening it now disconnects CameraX's copy instead of waiting for it.
            shoot(shot)
        } else {
            shootWhenReleased(shot)
        }
    }

    /** Gives up a shot that is still being taken and returns with the camera closed. */
    fun cancel() {
        // Not only for a pending shot: the preview may still be on its way back
        activity.cdTimer.hideRemaining()
        activity.stopBurstAnimation()
        pending = null
        stopAwaitingRelease()
        burst?.close()
        burst = null
    }

    // From the shutter press until the preview is back, going by what the preview is metering now
    private fun expectedWaitMs(shot: Shot): Long {
        val result = lastResult.value
        val timeNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val iso = result?.get(CaptureResult.SENSOR_SENSITIVITY)
        val engine: BurstEngine<*> = if (shot.vcam) VcamBurstEngine else PhotonBurstEngine
        val plan = if (timeNs != null && iso != null) {
            engine.plan(
                shot.style, shot.characteristics, shot.zoom, timeNs, iso, BURST_FRAMES, shot.bracketing,
            )
        } else {
            null
        }
        if (plan == null) return CAMERA_SWAP_MS + BURST_FRAMES * SHORTEST_FRAME_NS / 1_000_000
        val burstNs = (0 until plan.frames).sumOf { step ->
            val frameNs = if (shot.bracketing && plan.isBright(step)) plan.brightTimeNs else plan.timeNs
            maxOf(frameNs, SHORTEST_FRAME_NS)
        }
        return CAMERA_SWAP_MS + burstNs / 1_000_000
    }

    // PhotonCamera's way to zoom: the longest lens that does not crop more than asked, then the
    // rest digitally. 2x is the main lens cropped, 3x and 5x are the telephoto lenses.
    private fun pickLens(logical: CameraCharacteristics, zoom: Float): Lens {
        val reference = equivalentFocalLength(logical)
        val lenses = logical.physicalCameraIds.mapNotNull { id ->
            val lens = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull()
            val raw = lens?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
            val focal = lens?.let { equivalentFocalLength(it) }
            if (raw && focal != null && reference != null) {
                Triple(id, lens, (focal / reference).toFloat())
            } else {
                null
            }
        }
        val chosen = lenses.filter { it.third <= zoom * 1.05f }.maxByOrNull { it.third }
            ?: lenses.minByOrNull { it.third }
        Log.d(TAG, "zoom $zoom, lenses ${lenses.map { "${it.first}=${it.third}" }}, chose ${chosen?.first}")
        // The main lens through the logical camera, as before; it is the best tested path
        if (chosen == null || abs(chosen.third - 1f) < 0.05f) {
            return Lens(null, logical, maxOf(1f, zoom))
        }
        return Lens(chosen.first, chosen.second, maxOf(1f, zoom / chosen.third))
    }

    // From the diagonal of the sensor, so lenses with different sensor shapes compare
    private fun equivalentFocalLength(characteristics: CameraCharacteristics): Double? {
        val focal = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull() ?: return null
        val sensor: SizeF = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            ?: return null
        return focal * 43.27 / hypot(sensor.width.toDouble(), sensor.height.toDouble())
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
        burst = if (shot.vcam) {
            burstOf(shot, VcamBurstEngine) { frames, result, _ -> developVcam(shot, frames, result) }
        } else {
            burstOf(shot, PhotonBurstEngine) { frames, result, whiteBalance ->
                processPhoton(shot, frames, result, whiteBalance)
            }
        }.apply { start(cameraManager) }
    }

    private fun <F> burstOf(
        shot: Shot,
        engine: BurstEngine<F>,
        process: (List<F>, TotalCaptureResult, CaptureRequest?) -> Unit,
    ) = NightBurst(
        engine,
        shot.cameraId,
        shot.physicalId,
        shot.characteristics,
        shot.rawSize,
        shot.zoom,
        shot.focusDistance,
        capturer.camConfig.whiteBalance,
        shot.style,
        BURST_FRAMES,
        shot.bracketing,
        // Once the low latency open has failed, back to the full warm-up
        shot.previewExposure.takeUnless { shot.retried },
        shot.lowLatency && !shot.retried,
        // Vcam Engine estimates the light itself, PhotonCamera reads it from a request
        shot.ownWhiteBalance && !shot.vcam,
        onShot = { frames, result, whiteBalance ->
            mainExecutor.execute {
                onShot(shot, engine, frames) { process(frames, result, whiteBalance) }
            }
        },
        onError = { mainExecutor.execute { fail(shot, it) } },
    )

    private fun fail(shot: Shot, cause: Exception) {
        if (pending !== shot) return
        if (shot.lowLatency && !shot.retried) {
            Log.w(TAG, "low latency burst failed, waiting for CameraX to close the camera", cause)
            shot.retried = true
            burst?.close()
            burst = null
            shootWhenReleased(shot)
            return
        }
        cancel()
        capturer.onCaptureError(
            ImageCaptureException(ImageCapture.ERROR_UNKNOWN, "Unable to shoot the burst", cause)
        )
        restartPreview()
    }

    private fun restartPreview() {
        // Otherwise resuming binds the camera again
        if (activity.isStarted) capturer.camConfig.startCamera(true)
    }

    private fun <F> onShot(shot: Shot, engine: BurstEngine<F>, frames: List<F>, process: () -> Unit) {
        if (pending !== shot || shot.saver.isCancelled) {
            frames.forEach { engine.release(it) }
            return
        }
        pending = null
        burst = null
        isProcessing = true
        capturer.onCaptureSuccess()
        activity.showMessage(
            if (shot.style == BurstStyle.NIGHT) R.string.night_processing else R.string.photofoto_processing
        )
        // Brings the preview back while the engine works
        restartPreview()
        process()
    }

    private fun processPhoton(
        shot: Shot,
        frames: List<PhotonEngine.Frame>,
        result: TotalCaptureResult,
        whiteBalance: CaptureRequest?,
    ) {
        val cacheDir = File(activity.applicationContext.cacheDir, "night")
        runProcessing({ frames.forEach { it.release() } }) {
            check(PhotonEngine.awaitReady()) { "Vulkan pipelines are unavailable" }

            cacheDir.mkdirs()
            val jpeg = PhotonEngine.process(
                PhotonEngine.Burst(
                    shot.physicalId ?: shot.cameraId, shot.characteristics, result,
                    shot.rotationDegrees,
                    if (shot.style == BurstStyle.NIGHT) PhotonEngine.Style.NIGHT else PhotonEngine.Style.PHOTO,
                    frames, whiteBalance,
                ),
                File(cacheDir, "night_${System.currentTimeMillis()}"),
            )
            val bytes = jpeg.readBytes()
            jpeg.delete()
            shot.saver.saveRenderedJpeg(bytes)
        }
    }

    private fun developVcam(shot: Shot, frames: List<VcamFrame>, result: TotalCaptureResult) {
        val quality = capturer.camConfig.photoQuality.takeIf { it in 1..100 } ?: DEFAULT_QUALITY
        runProcessing({ frames.forEach(VcamBurstEngine::release) }) {
            val burst = VcamDevelop.burst(
                shot.characteristics, result, frames, shot.rotationDegrees, shot.style,
                shot.ownWhiteBalance,
            )
            // Both on: Engine+ it is
            burst.plus = capturer.camConfig.vcamPlusEnabled
            burst.viewfinder = shot.viewfinder
            val engine = if (burst.plus) "VCam Engine+" else "Vcam Engine"
            val bitmap = Bitmap.createBitmap(
                burst.outputWidth(), burst.outputHeight(), Bitmap.Config.ARGB_8888,
            )
            try {
                frames.forEach(VcamBurstEngine::handOver)
                val report = VcamEngine.process(burst, bitmap)
                Log.d(TAG, "$engine: $report")
                val jpeg = ByteArrayOutputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                        "Unable to encode the photo"
                    }
                    out.toByteArray()
                }
                val software = "$engine ${VcamEngine.version()}"
                shot.saver.saveRenderedJpeg(withExif(jpeg, shot, frames.first(), software, report))
            } finally {
                bitmap.recycle()
            }
        }
    }

    // What PhotonCamera's JPEGs carry: the burst's exposure, the lens and what the engine did
    private fun withExif(
        jpeg: ByteArray,
        shot: Shot,
        frame: VcamFrame,
        software: String,
        report: String,
    ): ByteArray = try {
        val exif = ExifInterface(ByteArrayInputStream(jpeg))
        val characteristics = shot.characteristics
        exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, software)
        exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, report)
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (frame.exposureTimeNs / 1e9).toString())
        exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, frame.iso.toString())
        characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()?.let {
            exif.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString())
        }
        characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.let {
            exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 1000).roundToInt()}/1000")
        }
        ByteArrayOutputStream(jpeg.size + EXIF_ROOM).use { out ->
            exif.saveAttributes(ByteArrayInputStream(jpeg), out)
            out.toByteArray()
        }
    } catch (e: Exception) {
        Log.w(TAG, "saving the Vcam Engine photo without its EXIF", e)
        jpeg
    }

    // One engine run on the processing thread; [release] frees the frames whatever happens
    private fun runProcessing(release: () -> Unit, work: () -> Unit) {
        processingExecutor.execute {
            try {
                work()
            } catch (e: Throwable) {
                // PhotonCamera logs its own failures instead of throwing them
                val failure = RuntimeException("${e.message}\n\n${recentLog()}", e)
                mainExecutor.execute { capturer.onNightProcessingError(failure) }
            } finally {
                release()
                mainExecutor.execute {
                    isProcessing = false
                    activity.stopBurstAnimation()
                }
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
