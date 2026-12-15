package app.grapheneos.camera.capturer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.vcam.npu.NpuDenoiser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * The NPU denoiser (NAFNet-SIDD, [NpuDenoiser]) on a finished JPEG, for every photo mode: decode,
 * denoise where there is noise, encode again. An Ultra HDR photo keeps its gain map (the decoded
 * bitmap carries it and compress writes it back). The caller keeps the original's EXIF.
 */
object NpuJpeg {
    // About 100 MB of native memory at this size; beyond it (50 MP) the photo goes as it is
    private const val MAX_PIXELS = 26_000_000L

    class Outcome(val jpeg: ByteArray?, val report: String)

    fun denoise(context: Context, jpeg: ByteArray, quality: Int): Outcome {
        val denoiser = NpuDenoiser.get(context)
        denoiser.prepare()
        if (!denoiser.isReady) {
            return Outcome(null, "not ready (${denoiser.backend()}" +
                    (denoiser.failure()?.let { ", $it" } ?: "") + ")")
        }
        if (denoiser.backend() != "NPU") {
            return Outcome(null, "skipped on ${denoiser.backend()} (slow)")
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth.toLong() * bounds.outHeight > MAX_PIXELS) {
            return Outcome(null, "skipped, ${bounds.outWidth}x${bounds.outHeight} too large")
        }
        val options = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
            ?: return Outcome(null, "decode failed")
        try {
            if (bitmap.config != Bitmap.Config.ARGB_8888 || bitmap.rowBytes != bitmap.width * 4) {
                return Outcome(null, "skipped, bitmap ${bitmap.config}")
            }
            // ARGB_8888 is R, G, B, A in memory
            val pixels = ByteBuffer.allocateDirect(bitmap.byteCount)
            bitmap.copyPixelsToBuffer(pixels)
            val result = try {
                denoiser.denoisePhoto(pixels, bitmap.width, bitmap.height, 4)
            } catch (e: Throwable) {
                return Outcome(null, "failed (${e.message ?: e.javaClass.simpleName})")
            }
            if (!result.changed) return Outcome(null, result.report)
            pixels.rewind()
            bitmap.copyPixelsFromBuffer(pixels)
            val out = ByteArrayOutputStream(jpeg.size + 64 * 1024)
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                return Outcome(null, "encode failed")
            }
            return Outcome(out.toByteArray(), result.report)
        } finally {
            bitmap.recycle()
        }
    }
}
