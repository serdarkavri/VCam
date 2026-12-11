package app.grapheneos.camera.capturer

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.vcam.photon.SamsungColour

private const val TAG = "NightBurst"

// Frames to let auto exposure and white balance settle in a freshly opened camera
private const val WARM_UP_MIN_FRAMES = 6
private const val QUICK_WARM_UP_MIN_FRAMES = 2
private const val WARM_UP_MAX_FRAMES = 20

// Each frame is copied out and closed as it arrives, so only a few are ever held
private const val IMAGE_BUFFERS = 6
private const val FEWEST_USABLE_FRAMES = 3
private const val TIMEOUT_MS = 15_000L

/**
 * Shoots a RAW burst on the camera by itself, with the exposure and frame count [style] gives the
 * metered scene. CameraX hands out one still at a time and applies a
 * manual exposure to its preview too, so every long frame waited about a second behind the preview;
 * here the whole burst goes to the sensor at once.
 *
 * CameraX has to be done with the camera before [start]. The work runs on a thread of its own, which
 * is also where [onShot] or [onError] is called, at most once. [onShot] comes while the camera is
 * still open, so that processing can start at once, and [onClosed] follows when it is closed; an
 * error is reported with the camera already closed. [close] may be called from any thread and
 * returns with the camera closed.
 *
 * With [openSession] the burst borrows a camera Vcam keeps open ([BurstSession]) instead: no open,
 * no warm-up, the viewfinder streams on through the burst, and "closed" means given back.
 */
class NightBurst<F>(
    // Plans the burst and keeps its frames
    private val engine: BurstEngine<F>,
    private val cameraId: String,
    // A lens of a logical camera to stream from; [characteristics] are then that lens's own
    private val physicalId: String?,
    private val characteristics: CameraCharacteristics,
    private val rawSize: Size,
    // Digital zoom on top of the lens, cropped from every frame
    private val zoom: Float,
    private val focusDistance: Float?,
    private val awbMode: Int,
    private val style: BurstStyle,
    private val maxFrames: Int,
    // Every third frame brighter, for the shadows
    private val bracketing: Boolean,
    // Exposure time and ISO the preview metered on this lens: no need to wait for exposure
    private val previewExposure: Pair<Long, Int>?,
    // Fewer frames before the burst, for a quicker shot
    private val quickWarmUp: Boolean,
    // Vcam's own white balance from the frames instead of the camera's
    private val ownWhiteBalance: Boolean,
    // The frames, one frame's result, and a request carrying Vcam's white balance, if any
    private val onShot: (List<F>, TotalCaptureResult, CaptureRequest?, CaptureResult?) -> Unit,
    private val onClosed: () -> Unit,
    private val onError: (Exception) -> Unit,
    // A camera already open and streaming, metered by its viewfinder
    private val openSession: BurstSession? = null,
) {
    private val handler = burstHandler
    private var closed = false
    private var device: CameraDevice? = null
    private var rawReader: ImageReader? = null
    private var warmUpReader: ImageReader? = null

    private var warmUpFrames = 0
    // The last warm-up frame the camera developed with a colour matrix: RAW-only burst frames
    // report identity in its place
    private var developed: CaptureResult? = null
    private var burstStartedAt = 0L
    private var frameCount = 0

    private val frames = ArrayList<F>()
    private val results = HashMap<Long, TotalCaptureResult>()
    private var failedCaptures = 0
    private var lostImages = 0

    private val timeout = Runnable {
        guard { throw IllegalStateException("The camera did not deliver the burst in time") }
    }

    // The session going away under the burst fails it
    private val borrower = BurstSession.Borrower { cause ->
        guard { throw IllegalStateException("The camera session closed", cause) }
    }

    @SuppressLint("MissingPermission")
    fun start(manager: CameraManager) {
        handler.postDelayed(timeout, TIMEOUT_MS)
        if (openSession != null) {
            handler.post { guard { shootBorrowed(openSession) } }
            return
        }
        handler.post {
            guard { manager.openCamera(cameraId, deviceCallback, handler) }
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(timeout)
        if (openSession != null) {
            // The camera and its reader are the session's
            openSession.giveBack(borrower)
        } else {
            runCatching { device?.close() }
            rawReader?.close()
            warmUpReader?.close()
        }
        device = null
        frames.forEach { engine.release(it) }
        frames.clear()
    }

    // Every step holds the monitor, so close() can't pull an image away while it is being copied
    @Synchronized
    private fun guard(step: () -> Unit) {
        if (closed) return
        try {
            step()
        } catch (e: Exception) {
            close()
            onError(e)
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            synchronized(this@NightBurst) {
                if (closed) {
                    camera.close()
                    return
                }
                device = camera
            }
            guard { configure(camera) }
        }

        override fun onDisconnected(camera: CameraDevice) = lost(camera, "disconnected")

        override fun onError(camera: CameraDevice, error: Int) = lost(camera, "error $error")

        private fun lost(camera: CameraDevice, reason: String) {
            camera.close()
            guard { throw IllegalStateException("Camera $reason") }
        }
    }

    private fun configure(camera: CameraDevice) {
        val raw = ImageReader.newInstance(
            rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, IMAGE_BUFFERS,
        )
        raw.setOnImageAvailableListener({ guard { takeImage(it) } }, handler)
        rawReader = raw

        // Stands in for a preview while the camera settles; nobody looks at these frames
        val size = warmUpSize()
        val warmUp = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        warmUp.setOnImageAvailableListener(
            { reader -> guard { reader.acquireLatestImage()?.close() } }, handler,
        )
        warmUpReader = warmUp

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) = guard {
                Log.d(TAG, "lens ${physicalId ?: cameraId}, raw $rawSize, zoom $zoom")
                val request = request(camera, CameraDevice.TEMPLATE_PREVIEW, warmUp.surface)
                session.setRepeatingRequest(request.build(), warmUpCallback, handler)
            }

            override fun onConfigureFailed(session: CameraCaptureSession) = guard {
                throw IllegalStateException("The camera rejected the night session")
            }
        }
        camera.createCaptureSession(
            SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(output(warmUp.surface), output(raw.surface)),
                { handler.post(it) },
                callback,
            )
        )
    }

    private fun shootBorrowed(open: BurstSession) {
        val borrowed = checkNotNull(open.borrow(borrower)) { "The camera session is not streaming" }
        device = borrowed.device
        rawReader = borrowed.raw
        borrowed.raw.setOnImageAvailableListener({ guard { takeImage(it) } }, handler)
        developed = open.developed
        shoot(borrowed.session, borrowed.result)
    }

    private fun output(surface: Surface) = OutputConfiguration(surface).apply {
        if (physicalId != null) setPhysicalCameraId(physicalId)
    }

    // Frames of one lens of a logical camera are described by that lens's own result
    private fun lensResult(result: TotalCaptureResult): TotalCaptureResult {
        if (physicalId == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return result
        return result.physicalCameraTotalResults[physicalId] ?: result
    }

    private fun warmUpSize(): Size {
        val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
        return sizes
            ?.filter { it.width <= 1440 && it.width * 3 == it.height * 4 }
            ?.maxByOrNull { it.width }
            ?: Size(640, 480)
    }

    private fun request(camera: CameraDevice, template: Int, target: Surface) =
        camera.createCaptureRequest(template).apply {
            addTarget(target)
            set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
            set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON,
            )
            // Faces, where the camera can find them: VcamPlus looks at the light on them
            val faceModes = characteristics.get(
                CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES
            )
            if (faceModes?.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true) {
                set(
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                    CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE,
                )
            }
            // Where the preview was focused, tap to focus included: no hunting in the dark
            if (focusDistance != null) {
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistance)
            }
        }

    private val warmUpCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) = guard {
            if (burstStartedAt != 0L) return@guard
            warmUpFrames++
            val lens = lensResult(result)
            if (SamsungColour.hasColour(lens)) {
                developed = lens
            } else if (SamsungColour.hasColour(result)) {
                developed = result
            }
            // 3A runs on the logical camera, the lens reports its own exposure
            val minFrames = if (quickWarmUp) QUICK_WARM_UP_MIN_FRAMES else WARM_UP_MIN_FRAMES
            // The first frames after the open carry a zero colour matrix: wait for one with colour
            if (warmUpFrames >= WARM_UP_MAX_FRAMES ||
                warmUpFrames >= minFrames && hasSettled(result) && developed != null
            ) {
                shoot(session, result)
            }
        }
    }

    private fun hasSettled(result: CaptureResult): Boolean {
        val exposure = result.get(CaptureResult.CONTROL_AE_STATE)
        val whiteBalance = result.get(CaptureResult.CONTROL_AWB_STATE)
        val focus = result.get(CaptureResult.CONTROL_AF_STATE)
        return (previewExposure != null || exposure != CameraMetadata.CONTROL_AE_STATE_SEARCHING) &&
                whiteBalance != CameraMetadata.CONTROL_AWB_STATE_SEARCHING &&
                focus != CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN
    }

    private fun shoot(session: CameraCaptureSession, result: TotalCaptureResult) {
        val camera = checkNotNull(device)
        val raw = checkNotNull(rawReader)
        val lens = lensResult(result)
        val meteredTimeNs = previewExposure?.first ?: checkNotNull(
            lens.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        )
        val meteredIso = previewExposure?.second ?: checkNotNull(
            lens.get(CaptureResult.SENSOR_SENSITIVITY) ?: result.get(CaptureResult.SENSOR_SENSITIVITY)
        )
        val plan = engine.plan(
            style, characteristics, zoom, meteredTimeNs, meteredIso, maxFrames, bracketing,
        )
        Log.d(
            TAG, "$style " + (if (openSession != null) "in session, " else "after $warmUpFrames frames ") +
                    (if (previewExposure != null) "preview metered" else "metered") +
                    " $meteredTimeNs ns ISO $meteredIso, " +
                    "burst ${plan.frames} x ${plan.timeNs} ns ISO ${plan.iso}" +
                    if (bracketing) ", bright ${plan.brightTimeNs} ns ISO ${plan.brightIso}" else ""
        )

        fun burstRequest(timeNs: Long, iso: Int) = request(
            camera, CameraDevice.TEMPLATE_STILL_CAPTURE, raw.surface,
        ).apply {
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, timeNs)
            set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            set(CaptureRequest.SENSOR_FRAME_DURATION, timeNs)
            // One white balance for every frame of the merge
            set(CaptureRequest.CONTROL_AWB_LOCK, true)
            openSession?.addViewfinder(this)
            // A lens the preview was not on focused itself while warming up: hold that focus
            val focused = lens.get(CaptureResult.LENS_FOCUS_DISTANCE)
            val focusable = (characteristics.get(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
            ) ?: 0f) > 0f
            if (focusDistance == null && focused != null && focusable) {
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, focused)
            }
        }.build()

        val normal = burstRequest(plan.timeNs, plan.iso)
        val bright = if (bracketing) burstRequest(plan.brightTimeNs, plan.brightIso) else normal

        frameCount = plan.frames
        burstStartedAt = SystemClock.elapsedRealtime()
        session.captureBurst(
            List(frameCount) { if (plan.isBright(it)) bright else normal }, burstCallback, handler,
        )
    }

    private val burstCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) = guard {
            val lens = lensResult(result)
            val timestamp = checkNotNull(lens.get(CaptureResult.SENSOR_TIMESTAMP))
            results[timestamp] = lens
            finishIfComplete()
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure,
        ) = guard {
            Log.w(TAG, "a frame failed, reason ${failure.reason}")
            failedCaptures++
            finishIfComplete()
        }

        override fun onCaptureBufferLost(
            session: CameraCaptureSession,
            request: CaptureRequest,
            target: Surface,
            frameNumber: Long,
        ) = guard {
            // A viewfinder frame lost in a session's burst is no RAW frame lost
            if (target != rawReader?.surface) return@guard
            Log.w(TAG, "lost the image of frame $frameNumber")
            lostImages++
            finishIfComplete()
        }
    }

    private fun takeImage(reader: ImageReader) {
        val image = reader.acquireNextImage() ?: return
        image.use { frames.add(engine.copyFrame(characteristics, it, zoom)) }
        finishIfComplete()
    }

    private fun finishIfComplete() {
        // Nothing to finish before the burst is under way
        if (frameCount == 0) return
        if (results.size + failedCaptures < frameCount) return
        val usable = frames.filter { results.containsKey(engine.timestampNs(it)) }
        if (usable.size < results.size - lostImages) return

        check(usable.size >= FEWEST_USABLE_FRAMES) {
            "Only ${usable.size} of $frameCount frames arrived"
        }
        for (frame in usable) {
            val result = results.getValue(engine.timestampNs(frame))
            engine.setExposure(
                frame,
                checkNotNull(result.get(CaptureResult.SENSOR_EXPOSURE_TIME)),
                checkNotNull(result.get(CaptureResult.SENSOR_SENSITIVITY)),
            )
        }
        val first = results.getValue(usable.minOf { engine.timestampNs(it) })
        Log.d(
            TAG, "${usable.size} frames in " +
                    "${SystemClock.elapsedRealtime() - burstStartedAt} ms"
        )

        val whiteBalance = if (ownWhiteBalance) whiteBalanceRequest(usable, first) else null

        // These now belong to the receiver, so close() must not release them
        frames.removeAll(usable)
        // Closing the camera takes about 0.3 s, which the engine need not wait for
        onShot(usable, first, whiteBalance, developed)
        close()
        onClosed()
    }

    // A request the engine reads its white balance from: AWB off with gains, as manual white
    // balance in PhotonCamera. Built while the camera is still open, never sent. A failure here
    // only costs the shot its own white balance.
    private fun whiteBalanceRequest(
        usable: List<F>,
        first: TotalCaptureResult,
    ): CaptureRequest? = try {
        val frame = usable.minBy { engine.timestampNs(it) }
        engine.neutralPoint(characteristics, first, frame)?.let { neutral ->
            checkNotNull(device).createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(checkNotNull(rawReader).surface)
                set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                set(
                    CaptureRequest.COLOR_CORRECTION_MODE,
                    CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
                )
                set(
                    CaptureRequest.COLOR_CORRECTION_GAINS,
                    RggbChannelVector(1 / neutral[0], 1f, 1f, 1 / neutral[2]),
                )
            }.build()
        }
    } catch (e: Exception) {
        Log.w(TAG, "no white balance of our own for this shot", e)
        null
    }

}

/** The thread every burst and [BurstSession] does its camera work on. */
internal val burstHandler: Handler by lazy { Handler(HandlerThread(TAG).apply { start() }.looper) }
