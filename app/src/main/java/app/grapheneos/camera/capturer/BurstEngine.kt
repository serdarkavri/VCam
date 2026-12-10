package app.grapheneos.camera.capturer

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import android.util.Range
import com.vcam.engine.VcamEngine
import com.vcam.photon.PhotonEngine
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class BurstStyle {
    /** A short handheld shutter, fewer frames in good light. */
    PHOTO,

    /** A long handheld shutter, every frame there is. */
    NIGHT,
}

/** Exposure of the burst's frames; with bracketing, some frames get the bright exposure. */
class BurstPlan(
    val timeNs: Long,
    val iso: Int,
    val frames: Int,
    val brightTimeNs: Long,
    val brightIso: Int,
    val isBright: (step: Int) -> Boolean,
)

/** The engine that merges a night or PhotoFoto burst: it plans the burst and keeps its frames. */
interface BurstEngine<F> {
    val supportsBracketing: Boolean

    fun plan(
        style: BurstStyle,
        characteristics: CameraCharacteristics,
        zoom: Float,
        meteredTimeNs: Long,
        meteredIso: Int,
        maxFrames: Int,
        bracketing: Boolean,
    ): BurstPlan

    /** Copies a RAW_SENSOR image out, cropped to the centre for a [zoom] above 1. */
    fun copyFrame(characteristics: CameraCharacteristics, image: Image, zoom: Float): F

    fun timestampNs(frame: F): Long

    fun setExposure(frame: F, timeNs: Long, iso: Int)

    fun release(frame: F)

    /**
     * The scene's neutral point from a frame, for an engine that reads Vcam's white balance from
     * a request; null if the engine estimates it itself or there is none.
     */
    fun neutralPoint(characteristics: CameraCharacteristics, result: CaptureResult, frame: F): FloatArray? =
        null
}

object PhotonBurstEngine : BurstEngine<PhotonEngine.Frame> {
    override val supportsBracketing = true

    override fun plan(
        style: BurstStyle,
        characteristics: CameraCharacteristics,
        zoom: Float,
        meteredTimeNs: Long,
        meteredIso: Int,
        maxFrames: Int,
        bracketing: Boolean,
    ): BurstPlan {
        val photonStyle = when (style) {
            BurstStyle.PHOTO -> PhotonEngine.Style.PHOTO
            BurstStyle.NIGHT -> PhotonEngine.Style.NIGHT
        }
        val plan = PhotonEngine.plan(
            photonStyle, characteristics, zoom, meteredTimeNs, meteredIso, maxFrames, bracketing,
        )
        return BurstPlan(
            plan.timeNs, plan.iso, plan.frames, plan.brightTimeNs, plan.brightIso, plan::isBright,
        )
    }

    override fun copyFrame(characteristics: CameraCharacteristics, image: Image, zoom: Float): PhotonEngine.Frame {
        val plane = image.planes[0]
        return PhotonEngine.copyFrame(
            characteristics, plane.buffer, image.width, image.height,
            plane.rowStride, image.timestamp, zoom,
        )
    }

    override fun timestampNs(frame: PhotonEngine.Frame) = frame.timestampNs()

    override fun setExposure(frame: PhotonEngine.Frame, timeNs: Long, iso: Int) =
        frame.setExposure(timeNs, iso)

    override fun release(frame: PhotonEngine.Frame) = frame.release()

    override fun neutralPoint(
        characteristics: CameraCharacteristics,
        result: CaptureResult,
        frame: PhotonEngine.Frame,
    ): FloatArray? = PhotonEngine.neutralPoint(characteristics, result, frame)
}

/** A RAW frame in native memory, cropped from a frame of [fullWidth] x [fullHeight]. */
class VcamFrame(
    val handle: Long,
    val timestampNs: Long,
    val cropX: Int,
    val cropY: Int,
    val width: Int,
    val height: Int,
    val fullWidth: Int,
    val fullHeight: Int,
) {
    var exposureTimeNs = 0L
    var iso = 0
    var released = false
}

/**
 * Vcam Engine: merges on the CPU, so it needs neither Vulkan nor arm64. Plans like PhotonCamera,
 * without its bracketing.
 */
object VcamBurstEngine : BurstEngine<VcamFrame> {
    // Longest handheld frame at a 24 mm equivalent focal length
    private const val NIGHT_LONGEST_NS = 200_000_000.0
    private const val PHOTO_LONGEST_NS = 66_000_000.0
    // The front camera has no optical stabilisation and a face moves: no slower than the preview
    private const val FRONT_NIGHT_LONGEST_NS = 66_000_000.0
    private const val FRONT_PHOTO_LONGEST_NS = 33_333_333.0
    private const val PHOTO_FEWEST_FRAMES = 8
    // PhotoFoto takes all frames from this ISO up, fewer below
    private const val PHOTO_ALL_FRAMES_ISO = 1600.0
    private const val SMALLEST_CROP = 64

    override val supportsBracketing = false

    override fun plan(
        style: BurstStyle,
        characteristics: CameraCharacteristics,
        zoom: Float,
        meteredTimeNs: Long,
        meteredIso: Int,
        maxFrames: Int,
        bracketing: Boolean,
    ): BurstPlan {
        val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: Range(100, 3200)
        val timeRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(100_000L, 250_000_000L)
        val front = characteristics.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        val handheld = when (style) {
            BurstStyle.NIGHT -> if (front) FRONT_NIGHT_LONGEST_NS else NIGHT_LONGEST_NS
            BurstStyle.PHOTO -> if (front) FRONT_PHOTO_LONGEST_NS else PHOTO_LONGEST_NS
        } * min(focalScale(characteristics, zoom), 1.0)
        val longest = min(handheld, timeRange.upper.toDouble())
        // The light the camera metered, spent on the longest shutter the hand allows
        val light = meteredTimeNs.toDouble() * meteredIso
        val timeNs = (light / isoRange.lower).coerceIn(timeRange.lower.toDouble(), max(longest, timeRange.lower.toDouble()))
        val iso = (light / timeNs).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
        val frames = when (style) {
            BurstStyle.NIGHT -> maxFrames
            BurstStyle.PHOTO -> {
                // Two more frames a stop of ISO, all of them from PHOTO_ALL_FRAMES_ISO up
                val stopsShort = ln(PHOTO_ALL_FRAMES_ISO / max(iso, 1)) / ln(2.0)
                (maxFrames - 2 * stopsShort).roundToInt().coerceIn(PHOTO_FEWEST_FRAMES, maxFrames)
            }
        }
        val time = timeNs.toLong()
        return BurstPlan(time, iso, frames, time, iso) { false }
    }

    // PhotonCamera's handheld scale: shorter shutters for longer lenses, longer with OIS
    private fun focalScale(characteristics: CameraCharacteristics, zoom: Float): Double {
        val focal = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull() ?: return 1.0
        val sensor = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            ?: return 1.0
        // 35 mm equivalent over the diagonal
        val diagonal = sqrt(sensor.width * sensor.width + sensor.height * sensor.height.toDouble())
        val focal35 = focal * 43.27 / diagonal * max(zoom, 1f)
        var scale = 24.0 / max(focal35, 10.0)
        val stabilisation = characteristics.get(
            CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
        )
        if (stabilisation?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
            scale *= 2.0
        }
        return scale.coerceIn(0.2, 2.5)
    }

    override fun copyFrame(characteristics: CameraCharacteristics, image: Image, zoom: Float): VcamFrame {
        val plane = image.planes[0]
        val scale = max(zoom, 1f)
        // Whole 2x2 quads, so the colour pattern stays where it was
        val width = ((image.width / scale).toInt() and 1.inv()).coerceIn(SMALLEST_CROP, image.width)
        val height = ((image.height / scale).toInt() and 1.inv()).coerceIn(SMALLEST_CROP, image.height)
        val x = (image.width - width) / 4 * 2
        val y = (image.height - height) / 4 * 2
        val handle = VcamEngine.copyFrame(plane.buffer, plane.rowStride, x, y, width, height)
        return VcamFrame(handle, image.timestamp, x, y, width, height, image.width, image.height)
    }

    override fun timestampNs(frame: VcamFrame) = frame.timestampNs

    override fun setExposure(frame: VcamFrame, timeNs: Long, iso: Int) {
        frame.exposureTimeNs = timeNs
        frame.iso = iso
    }

    /** Marks [frame] as the native engine's to free, which it does once it has merged it. */
    fun handOver(frame: VcamFrame) {
        synchronized(frame) { frame.released = true }
    }

    override fun release(frame: VcamFrame) {
        synchronized(frame) {
            if (frame.released) return
            frame.released = true
        }
        VcamEngine.freeFrame(frame.handle)
    }
}
