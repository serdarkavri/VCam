package app.grapheneos.camera.capturer

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import androidxc.exifinterface.media.ExifInterface
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// RAW + JPEG photos (CamConfig.rawDng): the RAW frame of a capture becomes a DNG beside the JPEG.
// DngCreator needs the frame's capture result, which CameraX does not hand out with the image, so
// the bound ImageCapture reports every result of its session here and the frame looks up its own
// by sensor timestamp.
class CaptureResults : CameraCaptureSession.CaptureCallback() {
    private val lock = ReentrantLock()
    private val arrived = lock.newCondition()
    private val results = ArrayDeque<TotalCaptureResult>()

    override fun onCaptureCompleted(
        session: CameraCaptureSession,
        request: CaptureRequest,
        result: TotalCaptureResult,
    ) {
        lock.withLock {
            results.addLast(result)
            while (results.size > KEEP) results.removeAt(0)
            arrived.signalAll()
        }
    }

    fun clear() = lock.withLock { results.clear() }

    // The result of the frame taken at timestampNs, waiting up to timeoutMs for it to arrive
    fun await(timestampNs: Long, timeoutMs: Long): TotalCaptureResult? = lock.withLock {
        var leftNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var found = find(timestampNs)
        while (found == null && leftNs > 0) {
            leftNs = arrived.awaitNanos(leftNs)
            found = find(timestampNs)
        }
        found
    }

    private fun find(timestampNs: Long): TotalCaptureResult? =
        results.lastOrNull { it.get(CaptureResult.SENSOR_TIMESTAMP) == timestampNs }

    companion object {
        // Preview results arrive too, at up to 30 a second: this covers more than a second
        private const val KEEP = 48
    }
}

// What a DNG needs besides the frame, fixed for one bind
class DngSource(
    val characteristics: CameraCharacteristics,
    val results: CaptureResults,
)

// The EXIF orientation of a frame turned by rotationDegrees, mirrored after that when mirror is
// set (the same mapping as Exif.flipHorizontally for the JPEG)
fun dngOrientation(rotationDegrees: Int, mirror: Boolean): Int = when (rotationDegrees) {
    90 -> if (mirror) ExifInterface.ORIENTATION_TRANSPOSE else ExifInterface.ORIENTATION_ROTATE_90
    180 -> if (mirror) ExifInterface.ORIENTATION_FLIP_VERTICAL else ExifInterface.ORIENTATION_ROTATE_180
    270 -> if (mirror) ExifInterface.ORIENTATION_TRANSVERSE else ExifInterface.ORIENTATION_ROTATE_270
    else -> if (mirror) ExifInterface.ORIENTATION_FLIP_HORIZONTAL else ExifInterface.ORIENTATION_NORMAL
}
