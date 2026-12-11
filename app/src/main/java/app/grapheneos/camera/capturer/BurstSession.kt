package app.grapheneos.camera.capturer

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import androidx.camera.core.ExposureState
import androidx.camera.core.ZoomState
import com.vcam.photon.SamsungColour

private const val TAG = "BurstSession"

// RAW buffers of the session's reader; a burst copies every frame out and closes it as it arrives
private const val RAW_BUFFERS = 6
// The viewfinder needs no more than this along its long side
private const val VIEWFINDER_MAX_WIDTH = 1920
// Side of the square a tap meters, as a share of the sensor's shorter side
private const val TAP_REGION = 0.15f

/**
 * Night and PhotoFoto with the camera held open by Vcam instead of CameraX: one Camera2 session
 * streams the viewfinder and keeps a RAW stream configured beside it. A shot borrows the open
 * session ([borrow], used by [NightBurst]) and sends its burst at once: no camera to take from
 * CameraX, open and let settle, and the viewfinder keeps streaming through the burst.
 *
 * Camera work runs on [burstHandler]; the methods may be called from any thread. [onStreaming]
 * comes on the main thread once the first viewfinder frame is out, [onError] on the main thread
 * when the session is lost, which leaves it closed. Zoom needs Android 11.
 */
class BurstSession(
    private val manager: CameraManager,
    val cameraId: String,
    /** Of the logical camera. RAW frames through it come from the main lens up to about 2.5x. */
    val characteristics: CameraCharacteristics,
    val rawSize: Size,
    awbMode: Int,
    private val onStreaming: (BurstSession) -> Unit,
    private val onError: (BurstSession, Exception) -> Unit,
) {
    /** The open session a burst shoots with, and the viewfinder's latest frame to plan it from. */
    class Borrowed(
        val device: CameraDevice,
        val session: CameraCaptureSession,
        val raw: ImageReader,
        val result: TotalCaptureResult,
    )

    /** Told on [burstHandler] when the session goes away under a borrowed burst. */
    fun interface Borrower {
        fun sessionLost(cause: Exception)
    }

    val viewfinderSize: Size = viewfinderSize(characteristics)

    private val handler = burstHandler
    private val mainHandler = Handler(Looper.getMainLooper())

    private val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
    } else {
        null
    } ?: Range(1f, 1f)
    private val exposureRange =
        characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    private val exposureStep =
        characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 1)
    private val activeArray =
        checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
    private val sensorOrientation =
        characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
    private val front = characteristics.get(CameraCharacteristics.LENS_FACING) ==
            CameraMetadata.LENS_FACING_FRONT
    private val focusable = (characteristics.get(
        CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
    ) ?: 0f) > 0f
    private val continuousFocus = characteristics.get(
        CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES
    )?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
    private val focusRegions =
        (characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
    private val exposureRegions =
        (characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0
    private val faceDetection = characteristics.get(
        CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES
    )?.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true

    @Volatile
    private var closed = false

    // burstHandler only
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var raw: ImageReader? = null
    private var viewfinder: Surface? = null
    private var borrower: Borrower? = null
    private var focusRegion: MeteringRectangle? = null
    private var openedAt = 0L

    @Volatile
    var isStreaming = false
        private set

    @Volatile
    var zoomRatio = 1f.coerceIn(zoomRange.lower, zoomRange.upper)
        private set

    @Volatile
    private var exposureIndex = 0

    @Volatile
    private var awbMode = awbMode

    /** The viewfinder's latest frame: the scene's exposure, where the lens is focused. */
    @Volatile
    var latest: TotalCaptureResult? = null
        private set

    /** The latest frame the camera developed with a colour matrix, for VcamPlus. */
    @Volatile
    var developed: CaptureResult? = null
        private set

    val zoomState: ZoomState
        get() {
            val ratio = zoomRatio
            return object : ZoomState {
                override fun getZoomRatio() = ratio
                override fun getMaxZoomRatio(): Float = zoomRange.upper
                override fun getMinZoomRatio(): Float = zoomRange.lower
                override fun getLinearZoom() = linearZoomOf(ratio)
            }
        }

    val exposureState: ExposureState
        get() {
            val index = exposureIndex
            return object : ExposureState {
                override fun getExposureCompensationIndex() = index
                override fun getExposureCompensationRange(): Range<Int> = exposureRange
                override fun getExposureCompensationStep(): Rational = exposureStep
                override fun isExposureCompensationSupported() =
                    exposureRange.lower != exposureRange.upper
            }
        }

    @SuppressLint("MissingPermission")
    fun start() {
        handler.post {
            if (closed) return@post
            openedAt = SystemClock.elapsedRealtime()
            try {
                manager.openCamera(cameraId, deviceCallback, handler)
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** The viewfinder's surface, sized [viewfinderSize]; the session is configured once it is in. */
    fun attachViewfinder(surface: Surface) {
        handler.post {
            if (closed) return@post
            viewfinder = surface
            configure()
        }
    }

    /** Closes the camera soon after; a borrowed burst is told it lost the session. */
    fun close() {
        closed = true
        handler.post { teardown() }
    }

    fun setZoomRatio(ratio: Float) {
        zoomRatio = ratio.coerceIn(zoomRange.lower, zoomRange.upper)
        update()
    }

    fun setLinearZoom(linear: Float) = setZoomRatio(zoomRatioOf(linear))

    fun setExposureIndex(index: Int) {
        exposureIndex = index.coerceIn(exposureRange.lower, exposureRange.upper)
        update()
    }

    fun setWhiteBalance(mode: Int) {
        awbMode = mode
        update()
    }

    /**
     * Focuses and meters on a tap at ([x], [y]) of a viewfinder [width] by [height], for [holdMs]
     * (0: until the next tap), then goes back to continuous focus.
     */
    fun focusAt(x: Float, y: Float, width: Int, height: Int, holdMs: Long) {
        if (width <= 0 || height <= 0) return
        val region = meteringRegion(x / width, y / height)
        handler.post {
            if (closed) return@post
            handler.removeCallbacks(resetFocus)
            focusRegion = region
            sendViewfinderRequest()
            trigger(CameraMetadata.CONTROL_AF_TRIGGER_START)
            if (holdMs > 0) handler.postDelayed(resetFocus, holdMs)
        }
    }

    /**
     * Lends the open session to a burst; on [burstHandler]. Null while it is not streaming. The
     * burst takes the RAW reader's listener over until [giveBack].
     */
    fun borrow(by: Borrower): Borrowed? {
        if (closed) return null
        val result = latest ?: return null
        val captureSession = session ?: return null
        borrower = by
        return Borrowed(checkNotNull(device), captureSession, checkNotNull(raw), result)
    }

    /** Ends a loan; any RAW frame still on its way is dropped. */
    fun giveBack(by: Borrower) {
        handler.post {
            if (borrower !== by) return@post
            borrower = null
            raw?.let { reader ->
                reader.setOnImageAvailableListener(drain, handler)
                runCatching { reader.acquireLatestImage()?.close() }
            }
        }
    }

    /** Frames a request the way the viewfinder is: zoom, white balance, statistics. */
    fun applyViewfinder(builder: CaptureRequest.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
        }
        builder.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
        // The viewfinder shows the RAW frame's field of view
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
        )
        builder.set(
            CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
            CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON,
        )
        if (faceDetection) {
            builder.set(
                CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE,
            )
        }
    }

    /** Sends a burst request to the viewfinder too, so it keeps streaming through the burst. */
    fun addViewfinder(builder: CaptureRequest.Builder) {
        applyViewfinder(builder)
        builder.addTarget(checkNotNull(viewfinder))
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (closed) {
                camera.close()
                return
            }
            device = camera
            configure()
        }

        override fun onDisconnected(camera: CameraDevice) = lost(camera, "disconnected")

        override fun onError(camera: CameraDevice, error: Int) = lost(camera, "error $error")

        private fun lost(camera: CameraDevice, reason: String) {
            camera.close()
            fail(IllegalStateException("Camera $reason"))
        }
    }

    private fun configure() {
        val camera = device ?: return
        val surface = viewfinder ?: return
        if (closed || raw != null) return
        try {
            val reader = ImageReader.newInstance(
                rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, RAW_BUFFERS,
            )
            reader.setOnImageAvailableListener(drain, handler)
            raw = reader
            camera.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface), OutputConfiguration(reader.surface)),
                    { handler.post(it) },
                    sessionCallback,
                )
            )
        } catch (e: Exception) {
            fail(e)
        }
    }

    private val sessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(configured: CameraCaptureSession) {
            // A closed session's device is closed by teardown(), which ends this one too
            if (closed) return
            session = configured
            sendViewfinderRequest()
        }

        override fun onConfigureFailed(configured: CameraCaptureSession) =
            fail(IllegalStateException("The camera rejected the viewfinder and RAW session"))
    }

    // A RAW frame nobody borrowed the session for
    private val drain = ImageReader.OnImageAvailableListener { reader ->
        runCatching { reader.acquireLatestImage()?.close() }
    }

    // Zoom and exposure change many times a second under a finger: one request per handler turn
    private val updateRequest = Runnable { sendViewfinderRequest() }

    private fun update() {
        handler.removeCallbacks(updateRequest)
        handler.post(updateRequest)
    }

    private fun sendViewfinderRequest() {
        val captureSession = session ?: return
        if (closed) return
        try {
            captureSession.setRepeatingRequest(
                viewfinderRequest().build(), viewfinderCallback, handler,
            )
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun viewfinderRequest() =
        checkNotNull(device).createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(checkNotNull(viewfinder))
            applyViewfinder(this)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposureIndex)
            val region = focusRegion
            if (region != null && exposureRegions) {
                set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            }
            if (focusable) {
                if (region != null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                    if (focusRegions) set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                } else if (continuousFocus) {
                    set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                    )
                }
            }
        }

    private fun trigger(trigger: Int) {
        if (!focusable || !focusRegions) return
        val captureSession = session ?: return
        try {
            captureSession.capture(
                viewfinderRequest().apply { set(CaptureRequest.CONTROL_AF_TRIGGER, trigger) }.build(),
                viewfinderCallback,
                handler,
            )
        } catch (e: Exception) {
            fail(e)
        }
    }

    private val resetFocus = Runnable {
        if (focusRegion == null) return@Runnable
        trigger(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
        focusRegion = null
        sendViewfinderRequest()
    }

    private val viewfinderCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            if (closed) return
            latest = result
            if (SamsungColour.hasColour(result)) developed = result
            if (!isStreaming) {
                isStreaming = true
                Log.d(
                    TAG, "camera $cameraId streaming " +
                            "${SystemClock.elapsedRealtime() - openedAt} ms after the open, " +
                            "viewfinder $viewfinderSize, raw $rawSize"
                )
                mainHandler.post { if (!closed) onStreaming(this@BurstSession) }
            }
        }
    }

    private fun fail(cause: Exception) {
        if (closed) return
        closed = true
        Log.e(TAG, "camera $cameraId session lost", cause)
        teardown()
        mainHandler.post { onError(this, cause) }
    }

    private fun teardown() {
        handler.removeCallbacks(resetFocus)
        handler.removeCallbacks(updateRequest)
        isStreaming = false
        borrower?.let {
            borrower = null
            it.sessionLost(IllegalStateException("The camera session closed"))
        }
        session = null
        runCatching { device?.close() }
        device = null
        raw?.close()
        raw = null
        viewfinder = null
    }

    // A tap on the viewfinder, which shows the sensor turned upright and, for the front camera,
    // mirrored. Regions are active array pixels of the zoomed field of view.
    private fun meteringRegion(viewX: Float, viewY: Float): MeteringRectangle {
        val u = viewX.coerceIn(0f, 1f).let { if (front) 1f - it else it }
        val v = viewY.coerceIn(0f, 1f)
        val (sensorX, sensorY) = when (sensorOrientation) {
            90 -> v to 1f - u
            180 -> 1f - u to 1f - v
            270 -> 1f - v to u
            else -> u to v
        }
        val width = activeArray.width()
        val height = activeArray.height()
        val half = (minOf(width, height) * TAP_REGION / 2).toInt()
        val x = (sensorX * width).toInt().coerceIn(half, width - half - 1)
        val y = (sensorY * height).toInt().coerceIn(half, height - half - 1)
        return MeteringRectangle(
            Rect(x - half, y - half, x + half, y + half),
            MeteringRectangle.METERING_WEIGHT_MAX - 1,
        )
    }

    // CameraX's linear zoom: even steps of the cropped width
    private fun zoomRatioOf(linear: Float): Float {
        if (linear >= 1f) return zoomRange.upper
        if (linear <= 0f) return zoomRange.lower
        val widest = 1f / zoomRange.lower
        val narrowest = 1f / zoomRange.upper
        return (1f / (widest - (widest - narrowest) * linear))
            .coerceIn(zoomRange.lower, zoomRange.upper)
    }

    private fun linearZoomOf(ratio: Float): Float {
        if (zoomRange.upper <= zoomRange.lower) return 0f
        val widest = 1f / zoomRange.lower
        val narrowest = 1f / zoomRange.upper
        return ((widest - 1f / ratio) / (widest - narrowest)).coerceIn(0f, 1f)
    }

    private companion object {
        fun viewfinderSize(characteristics: CameraCharacteristics): Size {
            val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(SurfaceHolder::class.java).orEmpty()
            return sizes
                .filter { it.width * 3 == it.height * 4 && it.width <= VIEWFINDER_MAX_WIDTH }
                .maxByOrNull { it.width }
                ?: Size(1440, 1080)
        }
    }
}
