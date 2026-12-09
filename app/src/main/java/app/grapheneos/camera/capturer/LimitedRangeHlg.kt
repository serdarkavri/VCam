package app.grapheneos.camera.capturer

import android.annotation.SuppressLint
import android.media.MediaFormat
import android.util.Log
import androidx.camera.video.Recorder
import androidx.camera.video.internal.encoder.EncoderConfig
import androidx.camera.video.internal.encoder.EncoderFactory
import androidx.camera.video.internal.encoder.EncoderImpl
import androidx.camera.video.internal.encoder.VideoEncoderConfig
import androidx.camera.video.internal.encoder.VideoEncoderDataSpace

private const val TAG = "LimitedRangeHlg"

// CameraX asks the video encoder for DATASPACE_BT2020_HLG, which Android defines as full range.
// HLG video is normally limited range (BT.2100, what the Samsung camera writes), and players that
// expect that show full-range HLG washed out. Asking the encoder for limited range changes the
// data space of its input surface, so the camera writes limited-range frames to match.
//
// Recorder.Builder#setVideoEncoderFactory is package-private and restricted, hence the reflection;
// the keep rule in proguard-rules.pro keeps it through R8. If it ever goes missing the recording
// is still HDR, only in full range.
@SuppressLint("RestrictedApi")
fun Recorder.Builder.useLimitedRangeHlg() {
    try {
        val factory = EncoderFactory { executor, config, sessionType ->
            EncoderImpl(executor, withLimitedRange(config), sessionType)
        }
        val setter = Recorder.Builder::class.java.getDeclaredMethod(
            "setVideoEncoderFactory", EncoderFactory::class.java
        )
        setter.isAccessible = true
        setter.invoke(this, factory)
    } catch (e: Exception) {
        Log.w(TAG, "Unable to request limited range HLG, recording in full range", e)
    }
}

@SuppressLint("RestrictedApi")
private fun withLimitedRange(config: EncoderConfig): EncoderConfig {
    if (config !is VideoEncoderConfig) return config
    val dataSpace = config.dataSpace
    if (dataSpace.standard != MediaFormat.COLOR_STANDARD_BT2020 ||
        dataSpace.transfer != MediaFormat.COLOR_TRANSFER_HLG
    ) {
        return config
    }
    return config.toBuilder().setDataSpace(
        VideoEncoderDataSpace.create(
            MediaFormat.COLOR_STANDARD_BT2020,
            MediaFormat.COLOR_TRANSFER_HLG,
            MediaFormat.COLOR_RANGE_LIMITED,
        )
    ).build()
}
