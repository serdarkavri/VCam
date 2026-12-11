package app.grapheneos.camera

import androidxc.exifinterface.media.ExifInterface
import java.util.TimeZone
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs


fun ExifInterface.fixExif(captureTime: Date) {
    val offsetTime = exifOffsetTime(TimeZone.getDefault().getOffset(captureTime.time))

    setAttribute(ExifInterface.TAG_OFFSET_TIME, offsetTime)
    setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offsetTime)
//    exifInterface.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, offset_time)

    val nowStrRep = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(captureTime)

    setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, nowStrRep)
    setAttribute(ExifInterface.TAG_DATETIME, nowStrRep)
}

private fun exifOffsetTime(offsetMillis: Int): String {
    val sign = if (offsetMillis < 0) '-' else '+'
    val totalMins = abs(offsetMillis) / (1000 * 60)
    return String.format(Locale.US, "%c%02d:%02d", sign, totalMins / 60, totalMins % 60)
}
