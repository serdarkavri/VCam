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
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import app.grapheneos.camera.CameraMode
import app.grapheneos.camera.R
import com.vcam.photon.PhotonEngine
import com.vcam.photon.SamTone
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

private const val TAG = "NightCapturer"
// What PhotonCamera shoots by default; photo mode takes fewer in good light
private const val BURST_FRAMES = 15
// How long CameraX gets to close the camera before the burst gives up
private const val CAMERA_RELEASE_TIMEOUT_MS = 3_000L
// What a shot costs on the S25 Ultra besides the frames: taking the camera from CameraX, letting it
// settle and bringing the preview back
private const val CAMERA_SWAP_MS = 3_000L
// The same for VcamPlus, which neither waits for CameraX nor for the exposure to settle
private const val QUICK_CAMERA_SWAP_MS = 1_000L
// A burst from the open session: only the hand-over to the engine
private const val SESSION_SWAP_MS = 200L
// VcamPlus shoots again while it works on this many bursts less one; each holds its frames
private const val QUICK_BURSTS_AT_ONCE = 2
// A frame takes at least this long however short its exposure is
private const val SHORTEST_FRAME_NS = 33_000_000L
// Zoom ratio at which the Samsung HAL may move the preview to the telephoto lens
private const val MAIN_LENS_MAX_ZOOM = 2.5f
/**
 * Night and PhotoFoto modes: a burst of RAW frames, merged by the PhotonCamera engine into one
 * JPEG, which then goes through the usual [ImageSaver]. Night mode (on cameras without a vendor
 * night extension) uses a long shutter, PhotoFoto PhotonCamera's photo mode exposure. The burst
 * takes the camera away from CameraX for a moment, see [NightBurst]. VcamPlus is the same engine
 * with quicker bursts and colours of its own, and gives the viewfinder back while the photo is
 * still in work. With a camera session of Vcam's own ([BurstSession]) the burst comes from the open
 * session and the viewfinder never leaves; a lens the session doesn't stream RAW from still takes
 * the camera for the shot.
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
        // The open session the burst borrows, null when the burst opens the camera itself
        val session: BurstSession?,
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
        // Quicker bursts and VcamPlus's colours
        val vcamPlus: Boolean,
        // Sam Engine's tone curve on a VcamPlus photo
        val samTone: Boolean,
        // Dial down Photon's own HDR / shadow-lifting tunables
        val photonLowHdr: Boolean,
        // Render 16-bit FP16 RAW directly in Rust instead of Photon's PostPipeline
        val rustRender: Boolean,
    ) {
        // A low latency shot falls back to waiting for CameraX once
        var retried = false
        // The viewfinder at the shutter press, whose colour a VcamPlus photo takes on
        var viewfinder: Bitmap? = null
        // Its frames went to the engine
        var delivered = false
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

    // Bursts whose photos are still in work. Main thread only.
    private var inProcessing = 0

    /** Whether another shot has to wait for a photo to finish. */
    val isBusy: Boolean
        get() = inProcessing >= if (capturer.camConfig.vcamPlusEnabled) QUICK_BURSTS_AT_ONCE else 1

    fun capture(imageCapture: ImageCapture?, saver: ImageSaver) {
        val open = capturer.camConfig.burstSession
        val camera = capturer.camConfig.camera
        if (open == null && (camera == null || imageCapture == null)) return

        val shot = try {
            PhotonEngine.init(activity)
            val cameraId: String
            val logical: CameraCharacteristics
            val zoom: Float
            val rotationDegrees: Int
            val preview: TotalCaptureResult?
            if (open != null) {
                cameraId = open.cameraId
                logical = open.characteristics
                zoom = open.zoomRatio
                rotationDegrees = sensorRotation(logical, capturer.camConfig.photoRotation)
                preview = open.latest
            } else {
                cameraId = Camera2CameraInfo.from(camera!!.cameraInfo).cameraId
                logical = Camera2Interop.getCameraCharacteristics(camera.cameraInfo)
                zoom = camera.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                rotationDegrees = camera.cameraInfo.getSensorRotationDegrees(imageCapture!!.targetRotation)
                preview = lastResult.value
            }
            val lens = if (capturer.camConfig.currentMode == CameraMode.PHOTOFOTO) {
                pickLens(logical, zoom)
            } else {
                Lens(null, logical, 1f)
            }
            val characteristics = lens.characteristics
            val focusable = (characteristics.get(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
            ) ?: 0f) > 0f
            // The preview's focus is only of use on the lens the preview is on
            val previewLens = preview?.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            val sameLens = lens.physicalId == null || lens.physicalId == previewLens
            val vcamPlus = capturer.camConfig.vcamPlusEnabled
            val rustRender = capturer.camConfig.rustRender
            // Vcam's own session hands the camera over at once too
            val lowLatency = vcamPlus || rustRender || open != null || capturer.camConfig.photonLowLatency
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
            // The session streams RAW from the logical camera, which is the main lens only while
            // the viewfinder is on it
            val inSession = open != null && open.isStreaming &&
                    lens.physicalId == null && meteredOnLens
            if (open != null) {
                Log.d(TAG, "zoom $zoom, " + if (inSession) "burst in session" else "camera taken for the burst")
            }
            Shot(
                saver,
                cameraId,
                lens.physicalId,
                characteristics,
                open.takeIf { inSession },
                when {
                    lens.physicalId != null -> largestRawSize(characteristics)
                    open != null -> open.rawSize
                    else -> imageCapture?.resolutionInfo?.resolution ?: largestRawSize(characteristics)
                },
                lens.zoom,
                rotationDegrees,
                preview?.get(CaptureResult.LENS_FOCUS_DISTANCE)?.takeIf { focusable && sameLens },
                if (capturer.camConfig.currentMode == CameraMode.PHOTOFOTO) {
                    BurstStyle.PHOTO
                } else {
                    BurstStyle.NIGHT
                },
                capturer.camConfig.currentMode == CameraMode.PHOTOFOTO &&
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
                vcamPlus = vcamPlus,
                samTone = vcamPlus && capturer.camConfig.samEngine,
                photonLowHdr = capturer.camConfig.photonLowHdr,
                rustRender = rustRender,
            )
        } catch (e: Throwable) {
            capturer.onCaptureError(
                ImageCaptureException(
                    ImageCapture.ERROR_UNKNOWN,
                    "Photon engine failed to start",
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
        if (shot.vcamPlus || shot.rustRender) shot.viewfinder = activity.lastFrame
        if (shot.session != null) {
            // The viewfinder streams on through the burst
            shoot(shot)
            return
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
        val result = shot.session?.latest ?: lastResult.value
        val timeNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val iso = result?.get(CaptureResult.SENSOR_SENSITIVITY)
        val plan = if (timeNs != null && iso != null) {
            PhotonBurstEngine(shot.vcamPlus).plan(
                shot.style, shot.characteristics, shot.zoom, timeNs, iso, BURST_FRAMES, shot.bracketing,
            )
        } else {
            null
        }
        val swapMs = when {
            shot.session != null -> SESSION_SWAP_MS
            shot.vcamPlus || shot.lowLatency -> QUICK_CAMERA_SWAP_MS
            else -> CAMERA_SWAP_MS
        }
        if (plan == null) return swapMs + BURST_FRAMES * SHORTEST_FRAME_NS / 1_000_000
        val burstNs = (0 until plan.frames).sumOf { step ->
            val frameNs = if (shot.bracketing && plan.isBright(step)) plan.brightTimeNs else plan.timeNs
            maxOf(frameNs, SHORTEST_FRAME_NS)
        }
        return swapMs + burstNs / 1_000_000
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

    // What CameraX's getSensorRotationDegrees gives for a target rotation
    private fun sensorRotation(characteristics: CameraCharacteristics, surfaceRotation: Int): Int {
        val sensor = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val degrees = when (surfaceRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val back = characteristics.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        return if (back) (sensor - degrees + 360) % 360 else (sensor + degrees) % 360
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
        burst = burstOf(
            shot, PhotonBurstEngine(shot.vcamPlus),
        ) { frames, result, whiteBalance, developed ->
            processPhoton(shot, frames, result, whiteBalance, developed)
        }.apply { start(cameraManager) }
    }

    private fun <F> burstOf(
        shot: Shot,
        engine: BurstEngine<F>,
        process: (List<F>, TotalCaptureResult, CaptureRequest?, CaptureResult?) -> Unit,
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
        shot.ownWhiteBalance,
        onShot = { frames, result, whiteBalance, developed ->
            mainExecutor.execute {
                onShot(shot, engine, frames) { process(frames, result, whiteBalance, developed) }
            }
        },
        onClosed = { mainExecutor.execute { onCameraClosed(shot) } },
        onError = { mainExecutor.execute { fail(shot, it) } },
        openSession = shot.session,
    )

    private fun fail(shot: Shot, cause: Exception) {
        if (pending !== shot) return
        // A burst in the session had the camera already; it has nothing to wait for
        if (shot.session == null && shot.lowLatency && !shot.retried) {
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
        shot.delivered = true
        inProcessing++
        capturer.onCaptureSuccess()
        activity.showMessage(
            if (shot.style == BurstStyle.NIGHT) R.string.night_processing else R.string.photofoto_processing
        )
        process()
    }

    // Brings the preview back while the engine works
    private fun onCameraClosed(shot: Shot) {
        // Cancelled, or the next shot has the camera by now
        if (!shot.delivered || pending != null) return
        burst = null
        if (shot.session != null) {
            // The viewfinder never left
            activity.cdTimer.hideRemaining()
            return
        }
        if (shot.vcamPlus) {
            // The viewfinder is the user's again; the photo follows
            activity.cdTimer.hideRemaining()
            activity.stopBurstAnimation()
        }
        restartPreview()
    }

    private fun processPhoton(
        shot: Shot,
        frames: List<PhotonEngine.Frame>,
        result: TotalCaptureResult,
        whiteBalance: CaptureRequest?,
        developed: CaptureResult?,
    ) {
        val cacheDir = File(activity.applicationContext.cacheDir, "night")
        if (shot.rustRender) {
            shot.saver.software = "Vcam Rust ${PhotonEngine.rustVersion()}"
        } else if (shot.vcamPlus) {
            shot.saver.software = if (shot.samTone) "VcamPlus Sam ${SamTone.VERSION}" else "VcamPlus"
        }
        runProcessing(shot, { frames.forEach { it.release() } }) {
            check(PhotonEngine.awaitReady()) { "Vulkan pipelines are unavailable" }

            cacheDir.mkdirs()
            val jpeg = PhotonEngine.process(
                PhotonEngine.Burst(
                    shot.physicalId ?: shot.cameraId, shot.characteristics, result,
                    shot.rotationDegrees,
                    if (shot.style == BurstStyle.NIGHT) PhotonEngine.Style.NIGHT else PhotonEngine.Style.PHOTO,
                    frames, whiteBalance, shot.vcamPlus, shot.viewfinder, shot.samTone, developed,
                    shot.photonLowHdr, shot.rustRender,
                ),
                File(cacheDir, "night_${System.currentTimeMillis()}"),
            )
            val bytes = jpeg.readBytes()
            jpeg.delete()
            val notes = listOfNotNull(
                PhotonEngine.colourSource()?.let { "Colour=$it" },
                PhotonEngine.colourReport()?.let { "ViewfinderColour=$it" },
                PhotonEngine.toneReport()?.let { "SamTone=$it" },
                PhotonEngine.renderReport()?.let { "Render=$it" },
            )
            if (notes.isNotEmpty()) shot.saver.descriptionNote = notes.joinToString("\n ")
            shot.saver.saveRenderedJpeg(bytes)
        }
    }

    // One engine run on the processing thread; [release] frees the frames whatever happens
    private fun runProcessing(shot: Shot, release: () -> Unit, work: () -> Unit) {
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
                    inProcessing--
                    // VcamPlus stopped it long ago; by now it may be the next shot's
                    if (!shot.vcamPlus) activity.stopBurstAnimation()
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
