package app.grapheneos.camera.capturer

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import com.vcam.photon.PhotonEngine
import com.vcam.photon.VcamPlus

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

/** PhotonCamera's engine, planning its own bursts or VcamPlus's quicker ones. */
class PhotonBurstEngine(private val vcamPlus: Boolean) : BurstEngine<PhotonEngine.Frame> {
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
        val plan = if (vcamPlus) {
            VcamPlus.plan(
                photonStyle, characteristics, zoom, meteredTimeNs, meteredIso, maxFrames, bracketing,
            )
        } else {
            PhotonEngine.plan(
                photonStyle, characteristics, zoom, meteredTimeNs, meteredIso, maxFrames, bracketing,
            )
        }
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
