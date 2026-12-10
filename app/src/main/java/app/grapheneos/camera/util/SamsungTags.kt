package app.grapheneos.camera.util

import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.Range
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.ExtendableBuilder

private const val TAG = "SamsungTags"

private class VendorTag(val name: String, val value: Any)

// The Samsung HAL lists 4K at 30 fps in the standard stream configuration map, so CameraX never
// asks for 4K at 60. Samsung's own camera app records it by passing these vendor tags with the
// requests. Only tags the camera itself lists in availableCaptureRequestKeys are ever used, never a
// key built from a name: a device that does not list one simply gets none of it.
private val SAMSUNG_FPS_TAGS = listOf(
    VendorTag("samsung.android.control.recordingMaxFps", 60),
    VendorTag("samsung.android.control.recordingMinFps", 60),
    VendorTag("samsung.android.control.recordingHint", 1.toByte()),
    VendorTag("samsung.android.control.samsungCamera", 1.toByte()),
    VendorTag("samsung.android.control.samsungSDK", 1.toByte()),
    VendorTag("samsung.android.uniplugin.fps", 60),
    VendorTag("org.codeaurora.qcamera3.sessionParameters.enableMCTFwithReferenceFrame", 1.toByte()),
)

// For photos: the multi-frame noise reduction and low light modes of the Qualcomm pipeline in the
// Samsung HAL. Session parameters, set when the session is configured.
private val SAMSUNG_PHOTO_TAGS = listOf(
    VendorTag("org.codeaurora.qcamera3.sessionParameters.enableMFNR", 1),
    VendorTag("org.codeaurora.qcamera3.sessionParameters.enableQLL", 1),
)

/**
 * Adds whichever of the photo vendor tags this camera lists to [builder] through Camera2 interop.
 * Returns the short names of the tags added.
 */
@Suppress("UNCHECKED_CAST")
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
fun <T> applySamsungPhotoTags(cameraInfo: CameraInfo, builder: ExtendableBuilder<T>): List<String> {
    val listed = listedRequestKeys(cameraInfo) ?: return emptyList()
    val tags = SAMSUNG_PHOTO_TAGS.filter { it.name in listed }
    Log.i(TAG, "Photo vendor tags listed by the camera: ${tags.map { it.name }}")
    val extender = Camera2Interop.Extender(builder)
    for (tag in tags) {
        extender.setCaptureRequestOption(listed.getValue(tag.name) as CaptureRequest.Key<Any>, tag.value)
    }
    return tags.map { it.name.substringAfterLast('.') }
}

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
private fun listedRequestKeys(cameraInfo: CameraInfo): Map<String, CaptureRequest.Key<*>>? = try {
    Camera2Interop.getCameraCharacteristics(cameraInfo)
        .availableCaptureRequestKeys.associateBy { it.name }
} catch (e: Exception) {
    Log.w(TAG, "No camera characteristics, skipping the vendor tags", e)
    null
}

/**
 * Adds the 60 fps request options to [builder] through Camera2 interop: the AE target range, plus
 * whichever of the Samsung vendor tags this camera lists. Returns how many vendor tags were added.
 */
@Suppress("UNCHECKED_CAST", "DEPRECATION")
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
fun <T> applySamsungFps60(cameraInfo: CameraInfo, builder: ExtendableBuilder<T>): Int {
    val listed = listedRequestKeys(cameraInfo) ?: return 0
    val tags = SAMSUNG_FPS_TAGS.filter { it.name in listed }
    Log.i(TAG, "Vendor tags listed by the camera: ${tags.map { it.name }}")
    if (tags.isEmpty()) return 0

    val extender = Camera2Interop.Extender(builder)
    extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(60, 60))
    for (tag in tags) {
        extender.setCaptureRequestOption(listed.getValue(tag.name) as CaptureRequest.Key<Any>, tag.value)
    }
    return tags.size
}
