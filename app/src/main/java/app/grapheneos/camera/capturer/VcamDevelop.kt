package app.grapheneos.camera.capturer

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import com.vcam.engine.VcamEngine
import kotlin.math.abs

/** What Vcam Engine needs to develop a burst, read from the camera's metadata. */
object VcamDevelop {
    // CIE XYZ (D50, as forward matrices give it) to linear sRGB (D65), Bradford adapted
    private val XYZ_D50_TO_SRGB = floatArrayOf(
        3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f, 1.9161415f, 0.0334540f,
        0.0719453f, -0.2289914f, 1.4052427f,
    )

    fun burst(
        characteristics: CameraCharacteristics,
        result: CaptureResult,
        frames: List<VcamFrame>,
        rotationDegrees: Int,
        style: BurstStyle,
        ownWhiteBalance: Boolean,
    ): VcamEngine.Burst {
        val first = frames.first()
        return VcamEngine.Burst().apply {
            this.frames = frames.map { it.handle }.toLongArray()
            width = first.width
            height = first.height
            cfa = checkNotNull(
                characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            ) { "The camera reports no colour filter arrangement" }
            black = blackLevels(characteristics, result)
            white = (result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                ?: characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
                ?: 1023).toFloat()
            val noise = noise(result, first.iso)
            noiseScale = noise.first
            noiseOffset = noise.second
            cameraNeutral = neutral(result)
            this.ownWhiteBalance = ownWhiteBalance
            colorMatrix = colorMatrix(characteristics, result)
            result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { map ->
                shading = FloatArray(map.gainFactorCount).also { map.copyGainFactors(it, 0) }
                shadingColumns = map.columnCount
                shadingRows = map.rowCount
            }
            fullWidth = first.fullWidth
            fullHeight = first.fullHeight
            cropX = first.cropX
            cropY = first.cropY
            rotation = rotationDegrees
            // As the preview shows it, like PhotonCamera; ImageCapturer flips it back if asked
            mirror = characteristics.get(CameraCharacteristics.LENS_FACING) ==
                    CameraMetadata.LENS_FACING_FRONT
            this.style = when (style) {
                BurstStyle.NIGHT -> VcamEngine.STYLE_NIGHT
                BurstStyle.PHOTO -> VcamEngine.STYLE_PHOTO
            }
        }
    }

    // Row by row over the 2x2 pattern
    private fun blackLevels(characteristics: CameraCharacteristics, result: CaptureResult): FloatArray {
        result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.takeIf { it.size >= 4 }?.let {
            return it.copyOf(4)
        }
        val pattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            ?: return FloatArray(4) { 64f }
        return FloatArray(4) { pattern.getOffsetForIndex(it % 2, it / 2).toFloat() }
    }

    // Mean of the colour channels' noise model; a guess from the ISO without one
    private fun noise(result: CaptureResult, iso: Int): Pair<Float, Float> {
        val profile = result.get(CaptureResult.SENSOR_NOISE_PROFILE)
        if (profile.isNullOrEmpty()) {
            val gain = iso.coerceAtLeast(50).toFloat()
            return Pair(1.5e-6f * gain, 1e-9f * gain * gain)
        }
        return Pair(
            profile.map { it.first }.average().toFloat(),
            profile.map { it.second }.average().toFloat(),
        )
    }

    private fun neutral(result: CaptureResult): FloatArray? {
        result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { point ->
            val g = point[1].toFloat()
            if (point.size == 3 && g > 0f) {
                return floatArrayOf(point[0].toFloat() / g, 1f, point[2].toFloat() / g)
            }
        }
        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: return null
        val green = (gains.greenEven + gains.greenOdd) / 2
        if (gains.red <= 0f || gains.blue <= 0f) return null
        return floatArrayOf(green / gains.red, 1f, green / gains.blue)
    }

    // The camera's own matrix for this shot; from the forward matrix if it gives none
    private fun colorMatrix(characteristics: CameraCharacteristics, result: CaptureResult): FloatArray? {
        result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { transform ->
            val matrix = elements(transform)
            if (!isIdentity(matrix)) return matrix
        }
        val forward = characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
            ?: characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
            ?: return null
        return multiply(XYZ_D50_TO_SRGB, elements(forward))
    }

    private fun elements(transform: ColorSpaceTransform) = FloatArray(9) {
        transform.getElement(it % 3, it / 3).toFloat()
    }

    private fun isIdentity(m: FloatArray) = (0 until 9).all {
        abs(m[it] - if (it % 4 == 0) 1f else 0f) < 1e-3f
    }

    private fun multiply(a: FloatArray, b: FloatArray) = FloatArray(9) {
        val row = it / 3
        val column = it % 3
        (0 until 3).sumOf { k -> (a[row * 3 + k] * b[k * 3 + column]).toDouble() }.toFloat()
    }
}
