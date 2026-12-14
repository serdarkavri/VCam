package app.grapheneos.camera.capturer

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.DngCreator
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.annotation.Px
import androidx.camera.core.ImageCapture
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.internal.compat.workaround.ExifRotationAvailability
import androidx.camera.core.internal.utils.ImageUtil
import androidxc.camera.core.impl.utils.Exif
import androidxc.exifinterface.media.ExifInterface
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.CapturedItem
import app.grapheneos.camera.IMAGE_NAME_PREFIX
import app.grapheneos.camera.ITEM_TYPE_IMAGE
import app.grapheneos.camera.capturer.ImageSaverException.Place
import app.grapheneos.camera.fixExif
import app.grapheneos.camera.util.ImageResizer
import app.grapheneos.camera.util.executeIfAlive
import app.grapheneos.camera.util.getTreeDocumentUri
import app.grapheneos.camera.util.removePendingFlagFromUri
import java.io.ByteArrayInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// see com.android.externalstorage.ExternalStorageProvider and
// com.android.internal.content.FileSystemProvider
// android.graphics.ImageFormat.JPEG_R (API 34): an Ultra HDR JPEG, SDR image plus gain map.
private const val IMAGE_FORMAT_JPEG_R = 0x1005

const val SAF_URI_HOST_EXTERNAL_STORAGE = "com.android.externalstorage.documents"

const val DEFAULT_MEDIA_STORE_CAPTURE_PATH = "DCIM/Camera"

/*
Based on androidx.camera.core.ImageSaver

Main differences:
- image saving stages are pipelined: extractJpegBytes(), saveImage() and generateThumbnail() can
execute concurrently, each processing a different image
- image is written to storage only once, after all the processing is completed. androidx ImageSaver
writes and reads it back from storage multiple times
- generateThumbnail() stage which removes the need to do an expensive ContentResolver call to
open a Uri during the thumbnail generation
- ImageProxy isn't held open for the whole duration of storage IO, it's closed as soon as possible
 */
class ImageSaver(
    val imageCapturer: ImageCapturer,
    val appContext: Context,
    val jpegQuality: Int,
    val storageLocation: String,
    val imageFileFormat: String,
    val imageCaptureMetadata: ImageCapture.Metadata,
    @Px val targetThumbnailWidth: Int,
    @Px val targetThumbnailHeight: Int,
) : ImageCapture.OnImageCapturedCallback()
{
    val captureTime = Date()
    val contentResolver = appContext.contentResolver
    val mainThreadExecutor = appContext.mainExecutor

    var isCancelled = false
        private set

    // EXIF software tag of a photo the app rendered itself, when it says which engine
    var software: String? = null

    // A line added to the EXIF image description of a photo the app rendered itself
    var descriptionNote: String? = null

    // Set for a RAW + JPEG capture, whose RAW frame becomes a DNG (see saveDng)
    var dngSource: DngSource? = null

    // The NPU denoiser on the finished JPEG (NpuJpeg); off for a photo an engine denoised already
    var npuDenoise = false

    fun cancelCaptureRequest() {
        isCancelled = true
    }

    // For a JPEG the app rendered itself (night mode). Its pixels are already upright.
    fun saveRenderedJpeg(jpeg: ByteArray) {
        origJpegBytes = jpeg
        shouldUseExifOrientation = true
        imageWriterExecutor.execute(this::saveImage)
    }

    override fun onCaptureSuccess(image: ImageProxy) {
        // A RAW + JPEG capture calls back once per frame, in either order. The JPEG is the photo.
        if (image.format == ImageFormat.RAW_SENSOR) {
            dngExecutor.execute { saveDng(image) }
            return
        }

        mainThreadExecutor.execute(imageCapturer::onCaptureSuccess)

        try {
            extractJpegBytes(image)
        } catch (e: Exception) {
            handleError(ImageSaverException(Place.IMAGE_EXTRACTION, e))
            return
        }

        imageWriterExecutor.execute(this::saveImage)
    }

    // based on androidx.camera.core.ImageSaver#imageToJpegByteArray(),
    // optimized to avoid extracting uncropped image twice and to close ImageProxy sooner
    @SuppressLint("RestrictedApi")
    @Throws(ImageUtil.CodecFailedException::class)
    private fun extractJpegBytes(image: ImageProxy) {
        try {
            val imageFormat = image.format
            isUltraHdr = imageFormat == IMAGE_FORMAT_JPEG_R
            cropRect = if (ImageUtil.shouldCropImage(image)) image.cropRect else null
            if (isUltraHdr && cropRect != null) {
                // Cropping re-encodes the primary image alone and would throw the gain map away
                Log.w(TAG, "Ultra HDR capture needs a crop, saving it uncropped")
                cropRect = null
            }

            origJpegBytes = if (isUltraHdr) {
                val buffer = image.planes[0].buffer
                ByteArray(buffer.remaining()).also { buffer.get(it) }
            } else if (imageFormat == ImageFormat.JPEG) {
                withoutTrailingPadding(ImageUtil.jpegImageToJpegByteArray(image))
            } else if (imageFormat == ImageFormat.YUV_420_888) {
                ImageUtil.yuvImageToJpegByteArray(image, cropRect, jpegQuality, 0)
            } else {
                throw IllegalStateException("unknown imageFormat $imageFormat")
            }

            shouldUseExifOrientation = ExifRotationAvailability().shouldUseExifOrientation(image)
            orientation = image.imageInfo.rotationDegrees
        } finally {
            /*
             from javadoc of the Image class:
             Since Images are often directly produced or consumed by hardware components, they are
             a limited resource shared across the system, and should be closed as soon as
             they are no longer needed.
             */
            image.close()
        }
    }

    private fun withoutTrailingPadding(jpeg: ByteArray): ByteArray {
        val length = jpeg.indexOfLast { it != 0.toByte() } + 1
        if (length == jpeg.size) {
            return jpeg
        }

        // Only zeros straight after the EOI marker are padding. Without the marker right before
        // them they may be image data, e.g. of a JPEG that ends early
        if (!endsWithEoiMarker(jpeg, length)) {
            return jpeg
        }

        return jpeg.copyOf(length)
    }

    private fun endsWithEoiMarker(jpeg: ByteArray, length: Int): Boolean {
        return length >= 2 && jpeg[length - 2] == 0xff.toByte() && jpeg[length - 1] == 0xd9.toByte()
    }

    private fun saveImage() {
        val item = try {
            saveImageInner()
        } catch (e: ImageSaverException) {
            handleError(e)
            return
        }

        imageCapturer.mActivity.thumbnailLoaderExecutor.executeIfAlive { generateThumbnail(item) }
    }

    private var cropRect: Rect? = null
    private var isUltraHdr = false
    private var origJpegBytes: ByteArray? = null
    // The JPEG before the NPU re-encoded it: the EXIF comes from here
    private var exifSourceBytes: ByteArray? = null
    private lateinit var processedJpegBytes: ByteArray
    private var shouldUseExifOrientation = false
    private var orientation = 0

    @Throws(ImageSaverException::class)
    private fun saveImageInner(): CapturedItem {
        val uncroppedJpegBytes = origJpegBytes!!
        if (cropRect != null) {
            try {
                // cropJpegByteArray call is slow, overhead from reflection doesn't matter in this case
                // copying out cropJpegByteArray method isn't worth the maintenance burden
                val cropJpegByteArray = ImageUtil::class.java.getDeclaredMethod(
                    "cropJpegByteArray",
                    ByteArray::class.java, Rect::class.java, Int::class.javaPrimitiveType)
                cropJpegByteArray.isAccessible = true
                origJpegBytes = cropJpegByteArray.invoke(null, uncroppedJpegBytes, cropRect, jpegQuality) as ByteArray
            } catch (e: Exception) {
                throw ImageSaverException(Place.IMAGE_CROPPING, e)
            }
        }

        if (npuDenoise) {
            denoiseOnNpu()
        }

        processedJpegBytes = if (isUltraHdr) {
            processUltraHdrExif(if (exifSourceBytes != null) origJpegBytes!! else uncroppedJpegBytes)
        } else {
            processExif(uncroppedJpegBytes)
        }

        val startOfWriting = timestamp()

        val uri = try {
            obtainOutputUri()!!
        } catch (e: Exception) {
            throw ImageSaverException(Place.FILE_CREATION, e)
        }

        val shouldFsync = when (uri.host) {
            MediaStore.AUTHORITY,
            SAF_URI_HOST_EXTERNAL_STORAGE ->
                true
            else ->
                false
        }

        try {
            contentResolver.openAssetFileDescriptor(uri, "w")!!.use {
                val fd = it.fileDescriptor
                val bytes = processedJpegBytes
                var off = 0
                val len = bytes.size
                do {
                    // "-1" is never returned to indicate an error, ErrnoException is thrown instead
                    off += Os.write(fd, bytes, off, len - off)
                } while (off != len)

                if (shouldFsync) {
                    Os.fsync(fd)
                }
            }
        } catch (e: Exception) {
            deleteIncompleteImage(uri)
            throw ImageSaverException(Place.FILE_WRITE, e)
        }

        if (saveToMediaStore()) {
            try {
                removePendingFlagFromUri(contentResolver, uri)
            } catch (e: Exception) {
                // don't delete the image in this case, since it's already fully written out
                throw ImageSaverException(Place.FILE_WRITE_COMPLETION, e)
            }
        }
        logDuration(startOfWriting) {"image writing (saveToMediaStore: ${saveToMediaStore()})"}

        val capturedItem = CapturedItem(ITEM_TYPE_IMAGE, dateString(), uri)
        mainThreadExecutor.execute { imageCapturer.onImageSaverSuccess(capturedItem) }
        return capturedItem
    }

    // NAFNet on the NPU, every photo mode (NpuJpeg). Its report goes into the EXIF description.
    private fun denoiseOnNpu() {
        val original = origJpegBytes!!
        val start = System.nanoTime()
        val outcome = try {
            NpuJpeg.denoise(appContext, original, jpegQuality)
        } catch (e: Exception) {
            Log.e(TAG, "NPU denoise failed", e)
            NpuJpeg.Outcome(null, "failed (${e.message})")
        }
        var report = outcome.report
        val denoised = outcome.jpeg
        if (denoised != null) {
            if (isUltraHdr && hasGainMapMarkers(original) && !hasGainMapMarkers(denoised)) {
                report += ", dropped: the gain map was lost"
            } else {
                exifSourceBytes = original
                origJpegBytes = denoised
            }
        }
        report += ", total ${(System.nanoTime() - start) / 1_000_000} ms"
        Log.i(TAG, "NPU denoise: $report")
        descriptionNote = listOfNotNull(descriptionNote, "NPU=$report").joinToString("\n ")
    }

    // Rewriting the EXIF of an Ultra HDR JPEG can drop the gain map's XMP or MPF segments, which
    // would silently turn the capture into a plain SDR photo. Keep the camera's own bytes when
    // that happens: a photo with a wrong orientation tag is better than a photo without its HDR.
    private fun processUltraHdrExif(original: ByteArray): ByteArray {
        val processed = try {
            processExif(original)
        } catch (e: ImageSaverException) {
            Log.w(TAG, "EXIF rewrite of an Ultra HDR capture failed, saving it unmodified", e)
            return original
        }
        if (hasGainMapMarkers(original) && !hasGainMapMarkers(processed)) {
            Log.w(TAG, "EXIF rewrite dropped the gain map, saving the Ultra HDR capture unmodified")
            return original
        }
        return processed
    }

    // The XMP gain map metadata ("hdrgm") and the multi-picture header ("MPF") both sit in the
    // segments before the primary image's pixel data.
    private fun hasGainMapMarkers(jpeg: ByteArray): Boolean {
        val head = jpeg.copyOf(minOf(jpeg.size, 128 * 1024))
        return indexOf(head, "hdrgm".toByteArray()) >= 0 && indexOf(head, "MPF".toByteArray()) >= 0
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    // based on EXIF update sequence in androidx.camera.core.ImageSaver#saveImageToTempFile(),
    // optimized to skip writing of the unfinished image to storage
    @Throws(ImageSaverException::class)
    private fun processExif(uncroppedJpegBytes: ByteArray): ByteArray {
        val startOfExifProcessing = timestamp()

        val exif: Exif
        try {
            exif = Exif.createFromInputStream(ByteArrayInputStream(exifSourceBytes ?: origJpegBytes))
            if (cropRect != null) {
                val orig = Exif.createFromInputStream(ByteArrayInputStream(uncroppedJpegBytes))
                orig.copyToCroppedImage(exif)
            }
        } catch (e: Exception) {
            throw ImageSaverException(Place.EXIF_PARSING, e)
        }

        // Overwrite the original orientation if the quirk exists.
        if (!shouldUseExifOrientation) {
            exif.rotate(orientation)
        }
        val metadata = imageCaptureMetadata
        if (metadata.isReversedHorizontal) {
            exif.flipHorizontally()
        }
        if (metadata.isReversedVertical) {
            exif.flipVertically()
        }

        val exifInterface = exif.exifInterface

        exifInterface.fixExif(captureTime)
        software?.let { exifInterface.setAttribute(ExifInterface.TAG_SOFTWARE, it) }
        descriptionNote?.let { note ->
            val text = exifInterface.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)
            exifInterface.setAttribute(
                ExifInterface.TAG_IMAGE_DESCRIPTION,
                if (text.isNullOrEmpty()) note else "$text\n $note",
            )
        }

        val location = metadata.location
        if (location != null) {
            exif.attachLocation(location)
        }

        val baos = ByteArrayOutputStream(origJpegBytes!!.size +
                // make sure buffer doesn't need to be resized due to additional EXIF attributes
                (100 * 1024))

        try {
            exifInterface.saveAttributes(ByteArrayInputStream(origJpegBytes), baos)
        } catch (e: Exception) {
            throw ImageSaverException(Place.EXIF_PARSING, e)
        }

        // let GC collect these large buffers
        origJpegBytes = null
        exifSourceBytes = null

        val res = baos.toByteArray()

        logDuration(startOfExifProcessing) {"exif processing"}

        return res
    }

    private fun generateThumbnail(item: CapturedItem) {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(processedJpegBytes))
        val bitmap = try {
            ImageDecoder.decodeBitmap(source, ImageResizer(targetThumbnailWidth, targetThumbnailHeight))
        } catch (e: IOException) {
            // Some HALs produce JPEGs that end early. The image is already saved by now, so it is
            // kept and goes without a thumbnail, like any other item that can't be decoded
            Log.w(TAG, "unable to generate a thumbnail", e)
            null
        }
        mainThreadExecutor.execute { imageCapturer.onThumbnailGenerated(item, bitmap) }
    }

    fun saveToMediaStore() = storageLocation == CamConfig.SettingValues.Default.STORAGE_LOCATION

    private fun dateString() =
        // it's important to include milliseconds (SSS), otherwise new image may overwrite the previous one
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(captureTime)

    private fun fileName(fileFormat: String = imageFileFormat): String {
        return IMAGE_NAME_PREFIX + dateString() + fileFormat
    }

    private fun mimeType() = MimeTypeMap.getSingleton().getMimeTypeFromExtension(imageFileFormat) ?: "image/*"

    @Throws(Exception::class)
    fun obtainOutputUri(fileFormat: String = imageFileFormat, mime: String = mimeType()): Uri? {
        if (saveToMediaStore()) {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName(fileFormat))
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, DEFAULT_MEDIA_STORE_CAPTURE_PATH)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            return contentResolver.insert(CamConfig.imageCollectionUri, cv)
        } else {
            try {
                val treeUri = Uri.parse(storageLocation)
                val treeDocumentUri = getTreeDocumentUri(treeUri)
                return DocumentsContract.createDocument(contentResolver, treeDocumentUri, mime, fileName(fileFormat))!!
            } catch (e: Exception) {
                appContext.mainExecutor.execute(imageCapturer::onStorageLocationNotFound)
                skipErrorDialog = true
                throw e
            }
        }
    }

    // The RAW frame of a RAW + JPEG capture, written as a DNG under the JPEG's name. Only the DNG
    // is lost when this fails, so a failure is logged and not reported: the JPEG is the photo.
    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun saveDng(image: ImageProxy) {
        var uri: Uri? = null
        try {
            val source = dngSource ?: return
            if (isCancelled) return
            val frame = image.image ?: throw IllegalStateException("RAW frame without an image")

            val result = source.results.await(frame.timestamp, DNG_RESULT_TIMEOUT_MS)
                ?: throw IllegalStateException("no capture result for frame ${frame.timestamp}")

            val dng = DngCreator(source.characteristics, result)
            try {
                dng.setOrientation(
                    dngOrientation(
                        image.imageInfo.rotationDegrees,
                        imageCaptureMetadata.isReversedHorizontal
                    )
                )
                imageCaptureMetadata.location?.let { dng.setLocation(it) }

                val target = obtainOutputUri(DNG_FILE_FORMAT, DNG_MIME_TYPE)!!
                uri = target
                contentResolver.openAssetFileDescriptor(target, "w")!!.use {
                    val out = BufferedOutputStream(FileOutputStream(it.fileDescriptor), 1 shl 16)
                    dng.writeImage(out, frame)
                    out.flush()
                    Os.fsync(it.fileDescriptor)
                }
            } finally {
                dng.close()
            }

            if (saveToMediaStore()) removePendingFlagFromUri(contentResolver, uri!!)
            Log.i(TAG, "DNG saved: ${fileName(DNG_FILE_FORMAT)}, ${frame.width}x${frame.height}")
        } catch (e: Exception) {
            Log.e(TAG, "Unable to save the DNG", e)
            uri?.let { deleteIncompleteImage(it) }
        } finally {
            image.close()
        }
    }

    private fun deleteIncompleteImage(uri: Uri) {
        try {
            val num = contentResolver.delete(uri, null, null)
            check(num == 1) { "unexpected number of deleted rows: $num" }
        } catch (deleteException: Exception) {
            Log.w(TAG, "unable to delete an incomplete image $uri", deleteException)
        }
    }

    // implementation of ImageCapture.OnImageCapturedCallback.onError
    override fun onError(exception: ImageCaptureException) {
        mainThreadExecutor.execute {
            if (isCancelled) return@execute
            imageCapturer.onCaptureError(exception)
        }
    }

    private var skipErrorDialog = false

    private fun handleError(e: ImageSaverException) {
        mainThreadExecutor.execute { imageCapturer.onImageSaverError(e, skipErrorDialog) }
    }

    companion object {
        val imageCaptureCallbackExecutor = Executors.newSingleThreadExecutor()
        private val imageWriterExecutor = Executors.newSingleThreadExecutor()
        // A DNG waits for its capture result and takes longer to write than the JPEG
        private val dngExecutor = Executors.newSingleThreadExecutor()

        private const val DNG_FILE_FORMAT = ".dng"
        private const val DNG_MIME_TYPE = "image/x-adobe-dng"
        private const val DNG_RESULT_TIMEOUT_MS = 1500L

        private const val TAG = "ImageSaver"
        private const val LOG_DURATION = false
    }

    private fun timestamp() = if (LOG_DURATION) System.nanoTime() else 0

    private fun logDuration(start: Long, lazyMessage: () -> String) {
        if (LOG_DURATION) {
            val now = timestamp()
            val us = (now - start) / 1000
            val durationStr = if (us < 10_000) "$us us" else "${us / 1000} ms"
            Log.d(TAG, "${lazyMessage()}: $durationStr")
        }
    }
}
