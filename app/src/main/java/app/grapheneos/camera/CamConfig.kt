package app.grapheneos.camera

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.Surface
import android.view.View
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.view.animation.LinearInterpolator
import android.widget.Button
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.DynamicRange
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.LowLightBoostState
import androidx.camera.core.SessionConfig
import androidx.camera.core.TorchState
import androidx.camera.core.UseCase
import androidx.camera.core.ZoomState
import androidx.camera.core.featuregroup.GroupableFeature
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.GroupableFeatures
import androidx.camera.video.VideoCapabilities
import androidx.camera.video.HighSpeedVideoSessionConfig
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.video.internal.muxer.MediaMuxerImpl
import app.grapheneos.camera.capturer.CaptureResults
import app.grapheneos.camera.capturer.DngSource
import app.grapheneos.camera.capturer.BurstSession
import app.grapheneos.camera.capturer.NightCapturer
import app.grapheneos.camera.capturer.ViewfinderStacker
import app.grapheneos.camera.capturer.useLimitedRangeHlg
import app.grapheneos.camera.util.applySamsungFps60
import app.grapheneos.camera.util.applySamsungPhotoTags
import androidx.core.content.ContextCompat
import androidx.core.view.children
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import app.grapheneos.camera.analyzer.QRAnalyzer
import app.grapheneos.camera.ktx.applyPreviewRatio
import app.grapheneos.camera.ui.activities.CaptureActivity
import app.grapheneos.camera.ui.activities.MainActivity
import app.grapheneos.camera.ui.activities.MoreSettings
import app.grapheneos.camera.ui.activities.SecureActivity
import app.grapheneos.camera.ui.activities.SecureMainActivity
import app.grapheneos.camera.ui.activities.VideoCaptureActivity
import app.grapheneos.camera.ui.activities.VideoOnlyActivity
import app.grapheneos.camera.ui.showIgnoringShortEdgeMode
import app.grapheneos.camera.util.edit
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import com.vcam.npu.NpuDenoiser
import com.google.common.util.concurrent.ListenableFuture

// note that enum constant name is used as a name of a SharedPreferences instance
enum class CameraMode(val extensionMode: Int, val uiName: Int) {
    QR_SCAN(ExtensionMode.NONE, R.string.qr_scan_mode),
    AUTO(ExtensionMode.AUTO, R.string.auto_mode),
    FACE_RETOUCH(ExtensionMode.FACE_RETOUCH, R.string.face_retouch_mode),
    PORTRAIT(ExtensionMode.BOKEH, R.string.portrait_mode),
    NIGHT(ExtensionMode.NIGHT, R.string.night_mode),
    // PhotonCamera's photo mode: a RAW burst merged by its engine
    PHOTOFOTO(ExtensionMode.NONE, R.string.photofoto_mode),
    // Photos stacked from viewfinder frames, colours as previewed (capturer/ViewfinderStacker)
    VIEWFINDER(ExtensionMode.NONE, R.string.viewfinder_mode),
    HDR(ExtensionMode.HDR, R.string.hdr_mode),
    CAMERA(ExtensionMode.NONE, R.string.camera),
    VIDEO(ExtensionMode.NONE, R.string.video),
}

// The NPU denoiser starts compiling this long after the camera opens
private const val NPU_PREPARE_DELAY_MS = 4_000L

@SuppressLint("UnsafeOptInUsageError")
class CamConfig(private val mActivity: MainActivity) {

    enum class GridType {
        NONE,
        THREE_BY_THREE,
        FOUR_BY_FOUR,
        GOLDEN_RATIO
    }

    object SettingValues {

        object Key {
            const val SELF_ILLUMINATION = "self_illumination"
            const val GEO_TAGGING = "geo_tagging"
            const val FLASH_MODE = "flash_mode"
            const val GRID = "grid"

            // obsolete, split into WAIT_FOR_FOCUS_LOCK and PHOTO_QUALITY
            const val EMPHASIS_ON_QUALITY = "emphasis_on_quality"
            const val FOCUS_TIMEOUT = "focus_timeout"
            const val VIDEO_QUALITY = "video_quality"
            const val ASPECT_RATIO = "aspect_ratio"
            const val INCLUDE_AUDIO = "include_audio"
            const val ENABLE_EIS = "enable_eis"
            const val ULTRA_HDR = "ultra_hdr"
            const val NATURAL_PROCESSING = "natural_processing"
            const val PHOTOFOTO_HDR = "photofoto_hdr"
            const val PHOTON_LOW_LATENCY = "photon_low_latency"
            const val PERSISTENT_SESSION = "persistent_session"
            const val VCAM_WHITE_BALANCE = "vcam_white_balance"
            const val SAM_ENGINE = "sam_engine"
            const val PHOTON_LOW_HDR = "photon_low_hdr"
            const val RUST_RENDER = "rust_render"
            const val NPU_DENOISE = "npu_denoise"
            const val SAMSUNG_TAGS = "samsung_tags"
            const val SEAMLESS_SWITCH = "seamless_switch"
            const val LOW_LIGHT_BOOST = "low_light_boost"
            const val RAW_DNG = "raw_dng"
            const val SLOW_MOTION = "slow_motion"
            const val PHOTON_ENGINE = "photon_engine"
            const val VCAM_PLUS = "vcam_plus_engine"
            const val HDR_VIDEO = "hdr_video"
            const val FPS_60 = "fps_60"
            const val SCAN = "scan"
            const val SCAN_ALL_CODES = "scan_all_codes"
            const val SAVE_IMAGE_AS_PREVIEW = "save_image_as_preview"
            const val SAVE_VIDEO_AS_PREVIEW = "save_video_as_preview"

            const val STORAGE_LOCATION = "storage_location"
            const val PREVIOUS_SAF_TREES = "previous_saf_trees"

            const val LAST_CAPTURED_ITEM_TYPE = "last_captured_item_type"
            const val LAST_CAPTURED_ITEM_DATE_STRING = "last_captured_item_date_string"
            const val LAST_CAPTURED_ITEM_URI = "last_captured_item_uri"

            const val PHOTO_QUALITY = "photo_quality"


            const val GYROSCOPE_SUGGESTIONS = "gyroscope_suggestions"

            const val CAMERA_SOUNDS = "camera_sounds"

            const val LIQUID_GLASS = "liquid_glass"

            const val ENABLE_ZSL = "enable_zsl"

            const val SELECT_HIGHEST_RESOLUTION = "select_highest_resolution"

            const val WAIT_FOR_FOCUS_LOCK = "wait_for_focus_lock"

            const val SELF_TIMER_DURATION = "self_timer_duration"
        }

        object Default {

            val GRID_TYPE = GridType.NONE
            const val GRID_TYPE_INDEX = 0

            const val ASPECT_RATIO = AspectRatio.RATIO_4_3

            val VIDEO_QUALITY = Quality.HIGHEST

            const val SELF_ILLUMINATION = false

            const val GEO_TAGGING = false

            const val FLASH_MODE = ImageCapture.FLASH_MODE_OFF

            const val FOCUS_TIMEOUT = "5s"

            const val INCLUDE_AUDIO = true

            const val ENABLE_EIS = true

            // Off until the S25 Ultra save path is verified on a real device
            const val ULTRA_HDR = false
            const val NATURAL_PROCESSING = false
            const val PHOTOFOTO_HDR = false
            const val PHOTON_LOW_LATENCY = false
            const val PERSISTENT_SESSION = false
            const val VCAM_WHITE_BALANCE = false
            const val SAM_ENGINE = false
            const val PHOTON_LOW_HDR = false
            const val RUST_RENDER = false
            const val NPU_DENOISE = true
            const val SAMSUNG_TAGS = false
            const val SEAMLESS_SWITCH = false
            const val LOW_LIGHT_BOOST = false
            const val RAW_DNG = false
            const val SLOW_MOTION = false
            const val PHOTON_ENGINE = true
            const val VCAM_PLUS = false

            // Off until HLG10 recording is verified on a real device
            const val HDR_VIDEO = false

            const val FPS_60 = false

            const val SCAN_ALL_CODES = false

            const val SAVE_IMAGE_AS_PREVIEW = true

            const val SAVE_VIDEO_AS_PREVIEW = true

            const val STORAGE_LOCATION = ""

            const val PHOTO_QUALITY = 95


            const val GYROSCOPE_SUGGESTIONS = false

            const val CAMERA_SOUNDS = true

            const val LIQUID_GLASS = false

            const val ENABLE_ZSL = false

            const val SELECT_HIGHEST_RESOLUTION = false

            const val WAIT_FOR_FOCUS_LOCK = false

            const val SELF_TIMER_DURATION = 0
        }
    }

    companion object {
        private const val TAG = "CamConfig"

        private const val PREVIEW_SNAP_DURATION = 200L
        private const val PREVIEW_SL_OVERLAY_DUR = 200L

        const val DEFAULT_LENS_FACING = CameraSelector.LENS_FACING_BACK

        val commonFormats = arrayOf(
            BarcodeFormat.AZTEC,
            BarcodeFormat.QR_CODE,
            BarcodeFormat.DATA_MATRIX,
            BarcodeFormat.PDF_417,
        )

        val imageCollectionUri: Uri = MediaStore.Images.Media.getContentUri(
            MediaStore.VOLUME_EXTERNAL_PRIMARY
        )!!

        val videoCollectionUri: Uri = MediaStore.Video.Media.getContentUri(
            MediaStore.VOLUME_EXTERNAL_PRIMARY
        )!!

        val DEFAULT_CAMERA_MODE = CameraMode.CAMERA

        const val COMMON_SHARED_PREFS_NAME = "commons"

        val FRONT_CAMERA_SELECTOR = CameraSelector.Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
            .build()

        val REAR_CAMERA_SELECTOR = CameraSelector.Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_BACK)
            .build()

        // Whether a vendor extension is usable, keyed by lens facing and extension mode (see
        // probeExtension). A verdict describes the device rather than any one activity and costs
        // binder round trips to reach, so it is kept for the process: every lock screen launch used
        // to re-probe what the session underneath it had already answered.
        private val extensionUsability = HashMap<Pair<Int, Int>, Boolean>()

        // Every setting that reaches one of the three probed SessionConfigs has to appear in the
        // key. A setting added to the ImageCapture, Recorder or Preview builder without being added
        // here would be answered from a verdict that predates it, which either takes in-video
        // snapshots away for no reason or keeps them on a camera that cannot bind them.
        private val snapshotDropReason = HashMap<SnapshotProbeKey, String?>()

        // A cache hit and a repeated probe reach the same verdict, so this is the only thing that
        // tells them apart from the outside.
        @VisibleForTesting
        var snapshotProbeCount = 0
            private set

        @VisibleForTesting
        fun clearSnapshotProbeCache() {
            snapshotDropReason.clear()
            snapshotProbeCount = 0
        }

        // The provider the verdicts above were probed through. A different instance means the
        // camera stack was reinitialized and none of them describe it any more.
        private var probedCameraProvider: ProcessCameraProvider? = null
    }

    private data class SnapshotProbeKey(
        val lensFacing: Int,
        val videoQuality: Quality,
        val usesFeatureGroup: Boolean,
        val captureMode: Int,
        val selectHighestResolution: Boolean,
        val hdr: Boolean,
        val fps60: Boolean,
    )

    var camera: Camera? = null

    // Asking CameraInfo for the zoom state is cheap for a plain camera but costs ~100 ms once an
    // extension is bound, because CameraX then queries the extension's zoom range through
    // CameraExtensionCharacteristics, which enumerates every vendor key. Read this snapshot instead
    // of the camera on any path that runs more than once per bind. It is null from the moment a
    // bind starts until attachZoomState has run, which is where that query was moved to.
    var zoomState: ZoomState? = null
        private set

    private var zoomStateSource: LiveData<ZoomState>? = null

    private val zoomStateObserver = Observer<ZoomState> {
        zoomState = it
        if (it.linearZoom != 0f || it.zoomRatio != 1f) {
            mActivity.zoomBar.updateThumb()
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    private val attachZoomState = Runnable {
        if (mActivity.isDestroyed || mActivity.isFinishing) return@Runnable

        zoomStateSource = camera?.cameraInfo?.zoomState?.also {
            it.observe(mActivity, zoomStateObserver)
        }

        zoomState = zoomStateSource?.value
    }

    private var cameraStateSource: LiveData<CameraState>? = null

    // A new bind is first told the error the camera last closed with, and a camera that keeps
    // failing mustn't be rebound in a loop, so only one that opened under this bind can be lost
    private var boundCameraOpened = false

    private val cameraStateObserver = Observer<CameraState> { onCameraStateChanged(it) }

    private var cameraReturnCallback: CameraManager.AvailabilityCallback? = null

    private var replacePreviewSurface = false

    var cameraProvider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null

    // The config of the latest bind, which is what unbinding it takes
    private var boundSessionConfig: SessionConfig? = null

    var imageCapture: ImageCapture? = null
        private set

    var preview: Preview? = null

    val allowedFormats: ArrayList<BarcodeFormat> = arrayListOf()

    private val cameraExecutor by lazy {
        Executors.newSingleThreadExecutor()
    }

    var videoCapture: VideoCapture<Recorder>? = null

    private var qrAnalyzer: QRAnalyzer? = null

    var iAnalyzer: ImageAnalysis? = null

    @set:VisibleForTesting
    var mPlayer = TunePlayer(mActivity)

    // note that Activities which implement SecureActivity interface (meaning they are accessible
    // from the lock screen) are forced to override getSharedPreferences()
    // and return an instance of in-memory EphemeralSharedPrefs, which are based on "real" prefs,
    // but never modify them
    val commonPref: SharedPreferences =
        mActivity.getSharedPreferences(COMMON_SHARED_PREFS_NAME, Context.MODE_PRIVATE)

    // Switching an engine restarts the app (More settings), so it is read once
    val photonEngineEnabled = commonPref.getBoolean(
        SettingValues.Key.PHOTON_ENGINE,
        SettingValues.Default.PHOTON_ENGINE
    )
    // VcamPlus runs on PhotonCamera's engine and takes its place while on
    val vcamPlusEnabled = commonPref.getBoolean(
        SettingValues.Key.VCAM_PLUS,
        SettingValues.Default.VCAM_PLUS
    )

    // PhotonCamera's native code is arm64 only and needs Vulkan, checked when it processes
    private val isPhotonUsable = (photonEngineEnabled || vcamPlusEnabled) &&
            "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS

    private lateinit var modePref: SharedPreferences

    var lastCapturedItem: CapturedItem? = null

    init {
        // The NPU denoiser (every photo mode) compiles its network once, in the background (about a
        // minute the first time, cached after that); a photo taken before it is ready goes without
        if (commonPref.getBoolean(
                SettingValues.Key.NPU_DENOISE,
                SettingValues.Default.NPU_DENOISE
            )
        ) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                { NpuDenoiser.get(mActivity).prepare() },
                NPU_PREPARE_DELAY_MS,
            )
        }
        if (mActivity !is SecureActivity) {
            CapturedItems.init(mActivity, this)
            fetchLastCapturedItemFromSharedPrefs()
        }
    }

    fun fetchLastCapturedItemFromSharedPrefs() {
        val type = commonPref.getInt(SettingValues.Key.LAST_CAPTURED_ITEM_TYPE, -1)
        val dateStr = commonPref.getString(SettingValues.Key.LAST_CAPTURED_ITEM_DATE_STRING, null)
        val uri = commonPref.getString(SettingValues.Key.LAST_CAPTURED_ITEM_URI, null)

        var item: CapturedItem? = null
        if (dateStr != null && uri != null) {
            val skip = type == ITEM_TYPE_IMAGE && mActivity is VideoOnlyActivity
            if (!skip) {
                item = CapturedItem(type, dateStr, Uri.parse(uri))
            }
        }
        lastCapturedItem = item
    }


    var isVideoMode = false
        private set
        get() {
            return field ||
                    mActivity is VideoCaptureActivity ||
                    mActivity is VideoOnlyActivity
        }

    val canTakePicture: Boolean
        get() {
            return imageCapture != null || (isViewfinderMode && iAnalyzer != null) ||
                    burstSession != null
        }

    // Night and PhotoFoto on a camera session of Vcam's own instead of CameraX (persistentSession).
    // CameraX is unbound while it is open, so camera and imageCapture are null.
    var burstSession: BurstSession? = null
        private set

    // A session that failed is not tried again until the camera is next released
    private var burstSessionFailed = false

    // The device's rotation for photos, which a session has no ImageCapture to keep
    var photoRotation = Surface.ROTATION_0

    val isViewfinderMode: Boolean
        get() = currentMode == CameraMode.VIEWFINDER

    var isQRMode = false
        private set

    val isFlashAvailable: Boolean
        get() = camera?.cameraInfo?.hasFlashUnit() ?: false

    // A front camera without a flash unit lights the scene with the screen (FLASH_MODE_SCREEN):
    // CameraX raises a white overlay at full brightness and lets exposure settle on it before the
    // shot. Photos taken through ImageCapture only.
    val isScreenFlashAvailable: Boolean
        get() = lensFacing == CameraSelector.LENS_FACING_FRONT && !isFlashAvailable &&
                !isVideoMode && !isPhotonBurst && !isViewfinderMode && imageCapture != null &&
                mActivity.previewView.screenFlash != null

    // ImageCapture rejects the screen flash on any other camera, so a stored screen flash
    // stays off there (the stored value is kept for the front camera)
    private fun usableFlashMode(mode: Int): Int =
        if (mode == ImageCapture.FLASH_MODE_SCREEN && !isScreenFlashAvailable) {
            ImageCapture.FLASH_MODE_OFF
        } else {
            mode
        }

    var isTorchOn: Boolean = false
        get() {
            return camera?.cameraInfo?.torchState?.value == TorchState.ON
        }
        set(value) {
            field = if (isFlashAvailable) {
                camera?.cameraControl?.enableTorch(value)
                // The torch turns low light boost off, and turning it off does not bring it back
                if (!value) applyLowLightBoost()
                value
            } else {
                false
            }
        }

    var currentMode: CameraMode = DEFAULT_CAMERA_MODE
        private set

    var aspectRatio: Int
        get() {
            return when {
                isVideoMode -> {
                    AspectRatio.RATIO_16_9
                }

                // The RAW burst is the whole sensor
                isPhotonBurst -> {
                    AspectRatio.RATIO_4_3
                }

                isQRMode -> {
                    AspectRatio.RATIO_4_3
                }

                else -> {
                    commonPref.getInt(
                        SettingValues.Key.ASPECT_RATIO,
                        SettingValues.Default.ASPECT_RATIO
                    )
                }
            }
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putInt(SettingValues.Key.ASPECT_RATIO, value)
            editor.apply()
        }

    var lensFacing = DEFAULT_LENS_FACING

    private var cameraSelector: CameraSelector = CameraSelector.Builder()
        .requireLensFacing(DEFAULT_LENS_FACING)
        .build()

    var gridType: GridType = SettingValues.Default.GRID_TYPE
        set(value) {
            val editor = commonPref.edit()
            editor.putInt(SettingValues.Key.GRID, GridType.values().indexOf(value))
            editor.apply()

            field = value
        }

    var videoQuality: Quality = SettingValues.Default.VIDEO_QUALITY
        get() {
            return if (modePref.contains(videoQualityKey)) {
                mActivity.settingsDialog.titleToQuality(
                    modePref.getString(videoQualityKey, "")!!
                )
            } else {
                SettingValues.Default.VIDEO_QUALITY
            }
        }
        set(value) {
            val option = mActivity.settingsDialog.videoQualitySpinner.selectedItem as String

            modePref.edit {
                putString(videoQualityKey, option)
            }

            field = value
        }

    private val videoQualityKey: String
        get() {

            val pf = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                "FRONT"
            } else {
                "BACK"
            }

            return "${SettingValues.Key.VIDEO_QUALITY}_$pf"
        }

    var flashMode: Int
        get() = if (imageCapture != null) imageCapture!!.flashMode else
            SettingValues.Default.FLASH_MODE
        set(flashMode) {

            if (::modePref.isInitialized) {
                modePref.edit {
                    putInt(SettingValues.Key.FLASH_MODE, flashMode)
                }
            }

            imageCapture?.flashMode = usableFlashMode(flashMode)
            mActivity.settingsDialog.updateFlashMode()
        }

    var focusTimeout = 5L
        set(value) {
            val option = if (value == 0L) {
                "Off"
            } else {
                "${value}s"
            }

            val editor = commonPref.edit()
            editor.putString(SettingValues.Key.FOCUS_TIMEOUT, option)
            editor.apply()

            field = value
        }

    var enableCameraSounds: Boolean
        get() {
            return commonPref.getBoolean(
                SettingValues.Key.CAMERA_SOUNDS,
                SettingValues.Default.CAMERA_SOUNDS
            )
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.CAMERA_SOUNDS, value)
            editor.apply()
        }

    /** The "Liquid Glass" look, see [app.grapheneos.camera.ui.ViewfinderGlass]. */
    var liquidGlass: Boolean
        get() {
            return commonPref.getBoolean(
                SettingValues.Key.LIQUID_GLASS,
                SettingValues.Default.LIQUID_GLASS
            )
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.LIQUID_GLASS, value)
            editor.apply()
        }

    var scanAllCodes: Boolean
        get() {
            return commonPref.getBoolean(
                SettingValues.Key.SCAN_ALL_CODES,
                SettingValues.Default.SCAN_ALL_CODES
            )
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.SCAN_ALL_CODES, value)
            editor.apply()

            if (isQRMode) {
                if (value) {
                    mActivity.setFlipCameraIcon(
                        R.drawable.cancel, R.string.stop_scanning_all_formats
                    )
                    mActivity.qrScanToggles.visibility = View.GONE
                } else {
                    mActivity.setFlipCameraIcon(
                        R.drawable.auto, R.string.scan_all_formats
                    )
                    mActivity.qrScanToggles.visibility = View.VISIBLE
                }
            }

            qrAnalyzer?.refreshHints()
        }

    var includeAudio: Boolean
        get() {
            return mActivity.settingsDialog.includeAudioToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.INCLUDE_AUDIO, value)
            editor.apply()

            mActivity.settingsDialog.includeAudioToggle.isChecked = value
        }

    var enableEIS: Boolean
        get() {
            return mActivity.settingsDialog.enableEISToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.ENABLE_EIS, value)
            editor.apply()

            mActivity.settingsDialog.enableEISToggle.isChecked = value
        }

    // Photo and video bound together, so switching between them needs no rebind (see
    // wantsCombinedSession). Off by default: the photo then shares the video session.
    var seamlessSwitch: Boolean
        get() {
            return mActivity.settingsDialog.seamlessSwitchToggle.isChecked
        }
        set(value) {
            commonPref.edit {
                putBoolean(SettingValues.Key.SEAMLESS_SWITCH, value)
            }

            mActivity.settingsDialog.seamlessSwitchToggle.isChecked = value
        }

    // Brighter preview and video in low light: the camera's own boost (Android 15+,
    // CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY), applied after each bind
    var lowLightBoost: Boolean
        get() {
            return mActivity.settingsDialog.lowLightBoostToggle.isChecked
        }
        set(value) {
            commonPref.edit {
                putBoolean(SettingValues.Key.LOW_LIGHT_BOOST, value)
            }

            mActivity.settingsDialog.lowLightBoostToggle.isChecked = value
        }

    // A burst meters from the preview, and viewfinder mode's frames are its photo: both keep the
    // camera's plain exposure
    val isLowLightBoostOffered: Boolean
        get() = !isPhotonBurst && !isViewfinderMode &&
                camera?.cameraInfo?.isLowLightBoostSupported == true

    private var lowLightBoostSource: LiveData<Int>? = null

    private val lowLightBoostObserver = Observer<Int> { state ->
        val name = when (state) {
            LowLightBoostState.ACTIVE -> "active"
            LowLightBoostState.INACTIVE -> "inactive"
            else -> "off"
        }
        Log.i(TAG, "Low light boost $name")
    }

    fun applyLowLightBoost() {
        val camera = camera ?: return
        if (!camera.cameraInfo.isLowLightBoostSupported) return
        val enable = lowLightBoost && isLowLightBoostOffered

        lowLightBoostSource?.removeObserver(lowLightBoostObserver)
        lowLightBoostSource = camera.cameraInfo.lowLightBoostState.also {
            it.observe(mActivity, lowLightBoostObserver)
        }

        val future = camera.cameraControl.enableLowLightBoostAsync(enable)
        future.addListener({
            try {
                future.get()
            } catch (exception: Exception) {
                // Refused when the session runs above 30 fps, or replaced by a newer request
                Log.w(TAG, "Low light boost $enable not applied", exception)
            }
        }, ContextCompat.getMainExecutor(mActivity))
    }

    // A DNG of the RAW frame beside each JPEG (OUTPUT_FORMAT_RAW_JPEG), in the plain photo mode
    var rawDng: Boolean
        get() {
            return mActivity.settingsDialog.rawDngToggle.isChecked
        }
        set(value) {
            commonPref.edit {
                putBoolean(SettingValues.Key.RAW_DNG, value)
            }

            mActivity.settingsDialog.rawDngToggle.isChecked = value
        }

    // Capture results of the bound session, for the DNG of a RAW + JPEG photo
    private val rawResults = CaptureResults()

    // Set while the bound ImageCapture takes RAW + JPEG photos
    var dngSource: DngSource? = null
        private set

    // The plain photo mode of an activity whose photos are saved as files (not a capture intent).
    // A photo of the shared photo/video session (seamlessSwitch) is a video snapshot, no RAW.
    private val isRawDngMode: Boolean
        get() = currentMode == CameraMode.CAMERA && mActivity.shouldShowCameraModeTabs()

    val isRawDngOffered: Boolean
        get() = isRawDngMode && !combinedSession &&
                camera?.cameraInfo?.let { isRawJpegSupported(it) } == true

    private fun isRawJpegSupported(info: CameraInfo): Boolean =
        ImageCapture.OUTPUT_FORMAT_RAW_JPEG in
                ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats

    private fun isRawJpegSupported(selector: CameraSelector): Boolean {
        val info = try {
            cameraProvider?.getCameraInfo(selector)
        } catch (exception: IllegalArgumentException) {
            null
        } ?: return false
        return isRawJpegSupported(info)
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun dngSourceOf(camera: Camera): DngSource? = try {
        val id = Camera2CameraInfo.from(camera.cameraInfo).cameraId
        val manager = mActivity.getSystemService(CameraManager::class.java)
        DngSource(manager.getCameraCharacteristics(id), rawResults)
    } catch (exception: Exception) {
        Log.e(TAG, "No camera characteristics for DNG", exception)
        null
    }

    // Slow motion video: a high-speed session (HighSpeedVideoSessionConfig) of preview and video
    // only, recorded at 120 fps or more and saved at 30 fps
    var slowMotion: Boolean
        get() {
            return mActivity.settingsDialog.slowMotionToggle.isChecked
        }
        set(value) {
            commonPref.edit {
                putBoolean(SettingValues.Key.SLOW_MOTION, value)
            }

            mActivity.settingsDialog.slowMotionToggle.isChecked = value
        }

    // Set for the rest of the process once the camera refuses the high-speed session
    private var slowMotionFailed = false

    // The high-speed recording capabilities of the camera behind selector, null without any
    private fun highSpeedCapabilities(selector: CameraSelector): VideoCapabilities? = try {
        cameraProvider?.getCameraInfo(selector)?.let { Recorder.getHighSpeedVideoCapabilities(it) }
    } catch (exception: IllegalArgumentException) {
        null
    }

    val isSlowMotionSupported: Boolean
        get() = isVideoMode && !slowMotionFailed &&
                camera?.cameraInfo?.let { Recorder.getHighSpeedVideoCapabilities(it) } != null

    // The fastest fixed frame rate up to 240 fps the camera records high-speed video at
    private fun slowMotionSession(
        videoCapture: VideoCapture<Recorder>,
        preview: Preview,
    ): HighSpeedVideoSessionConfig {
        val probe = HighSpeedVideoSessionConfig.Builder(videoCapture)
            .setPreview(preview)
            .setSlowMotionEnabled(true)
            .build()
        val ranges = try {
            cameraProvider?.getCameraInfo(cameraSelector)?.getSupportedFrameRateRanges(probe)
        } catch (exception: IllegalArgumentException) {
            null
        } ?: emptySet()
        val fps = ranges.filter { it.lower == it.upper && it.upper <= 240 }.maxOfOrNull { it.upper }
        Log.i(TAG, "Slow motion: frame rates $ranges, chose $fps")
        if (fps == null) return probe
        return HighSpeedVideoSessionConfig.Builder(videoCapture)
            .setPreview(preview)
            .setSlowMotionEnabled(true)
            .setFrameRateRange(Range(fps, fps))
            .build()
    }

    // The photo aspect ratio the user picked, whatever mode is current
    val photoAspectRatio: Int
        get() = commonPref.getInt(
            SettingValues.Key.ASPECT_RATIO,
            SettingValues.Default.ASPECT_RATIO
        )

    // Whether the latest bind serves the photo and the video mode at once
    private var combinedSession = false

    private fun isCombinable(mode: CameraMode) =
        mode == CameraMode.CAMERA || mode == CameraMode.VIDEO

    // One session for both modes: Preview, ImageCapture and VideoCapture, all set up as the video
    // mode sets them up. Video is always 16:9, so the photo has to be as well.
    private val wantsCombinedSession: Boolean
        get() = seamlessSwitch && isSeamlessSwitchOffered && !slowMotion &&
                photoAspectRatio == AspectRatio.RATIO_16_9

    // Photo or video mode, in an activity that offers both
    val isSeamlessSwitchOffered: Boolean
        get() = isCombinable(currentMode) && mActivity.shouldShowCameraModeTabs() &&
                !mActivity.requiresVideoModeOnly

    // Whether switching to mode keeps the bound session (see switchModeInSession)
    fun canSwitchInSession(mode: CameraMode): Boolean =
        combinedSession && camera != null && isCombinable(currentMode) && isCombinable(mode) &&
                seamlessSwitch && !slowMotion && photoAspectRatio == AspectRatio.RATIO_16_9

    var ultraHdr: Boolean
        get() {
            return mActivity.settingsDialog.ultraHdrToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.ULTRA_HDR, value)
            editor.apply()

            mActivity.settingsDialog.ultraHdrToggle.isChecked = value
        }

    // White balance preset for photos. Not saved: a preset picked for one light is wrong in the next.
    var whiteBalance = CaptureRequest.CONTROL_AWB_MODE_AUTO
        set(value) {
            if (field == value) return
            field = value
            burstSession?.setWhiteBalance(value)
            applyColorSettings()
        }

    // Holds automatic white balance at what it reads now. Not saved, and off again after each
    // bind: another camera or mode has to meter its own light first.
    var whiteBalanceLock = false
        set(value) {
            if (field == value) return
            field = value
            mActivity.settingsDialog.whiteBalanceLockToggle.isChecked = value
            applyColorSettings()
        }

    val isWhiteBalanceLockSupported: Boolean
        get() = camera?.let {
            Camera2CameraInfo.from(it.cameraInfo)
                .getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)
        } == true

    // Less sharpening and noise reduction from the camera: more grain, no smeared detail
    var naturalProcessing: Boolean
        get() {
            return mActivity.settingsDialog.naturalProcessingToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.NATURAL_PROCESSING, value)
            editor.apply()

            mActivity.settingsDialog.naturalProcessingToggle.isChecked = value
            applyColorSettings()
        }

    // PhotoFoto bursts take every third frame brighter, as PhotonCamera's bracketing does
    var photofotoHdr: Boolean
        get() {
            return mActivity.settingsDialog.photofotoHdrToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.PHOTOFOTO_HDR, value)
            editor.apply()

            mActivity.settingsDialog.photofotoHdrToggle.isChecked = value
        }

    // Samsung's vendor tags: the 60 fps video mode, and the Qualcomm multi-frame photo modes the
    // camera lists. Off, the camera gets nothing but standard CameraX requests.
    var samsungTags: Boolean
        get() {
            return mActivity.settingsDialog.samsungTagsToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.SAMSUNG_TAGS, value)
            editor.apply()

            mActivity.settingsDialog.samsungTagsToggle.isChecked = value
        }

    val isSamsungDevice = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    // Night and PhotoFoto photos take their white balance from Vcam instead of the camera
    var vcamWhiteBalance: Boolean
        get() {
            return mActivity.settingsDialog.vcamWhiteBalanceToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.VCAM_WHITE_BALANCE, value)
            editor.apply()

            mActivity.settingsDialog.vcamWhiteBalanceToggle.isChecked = value
        }

    // VcamPlus photos take the Samsung camera's tone (Sam Engine, com.vcam.photon.SamTone)
    // The NPU denoiser (NAFNet) on noisy photos, every photo mode (ImageSaver, NpuJpeg)
    var npuDenoise: Boolean
        get() {
            return mActivity.settingsDialog.npuToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.NPU_DENOISE, value)
            editor.apply()
            if (value) NpuDenoiser.get(mActivity).prepare()

            mActivity.settingsDialog.npuToggle.isChecked = value
        }

    var samEngine: Boolean
        get() {
            return mActivity.settingsDialog.samEngineToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.SAM_ENGINE, value)
            editor.apply()

            mActivity.settingsDialog.samEngineToggle.isChecked = value
        }

    var photonLowHdr: Boolean
        get() {
            return mActivity.settingsDialog.photonLowHdrToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.PHOTON_LOW_HDR, value)
            editor.apply()

            mActivity.settingsDialog.photonLowHdrToggle.isChecked = value
        }

    var rustRender: Boolean
        get() {
            return mActivity.settingsDialog.rustRenderToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.RUST_RENDER, value)
            editor.apply()

            mActivity.settingsDialog.rustRenderToggle.isChecked = value
        }

    // Night and PhotoFoto keep the camera open in a Camera2 session of Vcam's own: see BurstSession
    var persistentSession = SettingValues.Default.PERSISTENT_SESSION
        private set

    fun updatePersistentSession(value: Boolean) {
        if (persistentSession == value) return
        persistentSession = value
        commonPref.edit { putBoolean(SettingValues.Key.PERSISTENT_SESSION, value) }
        if (isPhotonBurst) startCamera(true)
    }

    // Night and PhotoFoto bursts take the camera from CameraX at once and meter less
    var photonLowLatency: Boolean
        get() {
            return mActivity.settingsDialog.photonLowLatencyToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.PHOTON_LOW_LATENCY, value)
            editor.apply()

            mActivity.settingsDialog.photonLowLatencyToggle.isChecked = value
        }

    // Photos only, night shots included. A vendor extension runs its own color processing.
    val isPhotoColorAdjustable: Boolean
        get() = !isVideoMode && !isQRMode &&
                (currentMode.extensionMode == ExtensionMode.NONE || isPhotonBurst)

    // Exposure and white balance held while viewfinder mode takes its frames
    private var captureLock = false

    // Returns the request's future, or null without a camera
    fun setCaptureLock(locked: Boolean): ListenableFuture<Void?>? {
        captureLock = locked
        return applyColorSettings()
    }

    // Through Camera2CameraControl because CameraX asks for automatic white balance itself, and
    // only options set this way override that. They are kept per camera: set them after each bind.
    // Each call replaces all of them, so every option set this way has to be added here.
    private fun applyColorSettings(): ListenableFuture<Void?>? {
        val camera = camera ?: return null
        val options = CaptureRequestOptions.Builder()
        if (captureLock) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        if (isPhotoColorAdjustable && whiteBalance != CaptureRequest.CONTROL_AWB_MODE_AUTO) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, whiteBalance)
        }
        if (isPhotoColorAdjustable && !isPhotonBurst && whiteBalanceLock) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        // Night shots are merged from RAW frames, which the camera does not process. Viewfinder
        // mode keeps the camera's own sharpening: its frames are the photo, and its merge only
        // adds a light luma sharpening on top. Its noise reduction is set below.
        if (isPhotoColorAdjustable && !isPhotonBurst && !isViewfinderMode && naturalProcessing) {
            val info = Camera2CameraInfo.from(camera.cameraInfo)
            val edgeModes =
                info.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            if (edgeModes?.contains(CameraMetadata.EDGE_MODE_OFF) == true) {
                options.setCaptureRequestOption(
                    CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF
                )
            }
            val noiseModes = info.getCameraCharacteristic(
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
            )
            if (noiseModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL) == true) {
                options.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
                )
            }
        }
        // Viewfinder mode, while its frames are taken: in low light the camera's noise reduction
        // smears fine texture (stubble, hair) into flat patches. Turned down to MINIMAL, the
        // frames keep that texture and ViewfinderStacker's merge removes the noise. The
        // viewfinder shows the noisier frames only for the moment of the shot.
        if (isViewfinderMode && captureLock) {
            val noiseModes = Camera2CameraInfo.from(camera.cameraInfo).getCameraCharacteristic(
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
            )
            if (noiseModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL) == true) {
                options.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
                )
            }
        }
        return Camera2CameraControl.from(camera.cameraControl)
            .setCaptureRequestOptions(options.build())
    }

    var hdrVideo: Boolean
        get() {
            return mActivity.settingsDialog.hdrVideoToggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.HDR_VIDEO, value)
            editor.apply()

            mActivity.settingsDialog.hdrVideoToggle.isChecked = value
        }

    var fps60: Boolean
        get() {
            return mActivity.settingsDialog.fps60Toggle.isChecked
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.FPS_60, value)
            editor.apply()

            mActivity.settingsDialog.fps60Toggle.isChecked = value
        }

    // Whether the camera the next bind will use reports a frame rate range that reaches 60 fps.
    fun isFps60Supported(): Boolean {
        val cameraInfo = try {
            cameraProvider?.getCameraInfo(
                CameraSelector.Builder().requireLensFacing(lensFacing).build()
            )
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Unable to resolve camera info for the 60 fps check", exception)
            null
        } ?: return false

        return cameraInfo.supportedFrameRateRanges.any { it.upper >= 60 }
    }

    // Whether the camera the next bind will use can record 10-bit HLG video.
    fun isHdrVideoSupported(): Boolean {
        val cameraInfo = try {
            cameraProvider?.getCameraInfo(
                CameraSelector.Builder().requireLensFacing(lensFacing).build()
            )
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Unable to resolve camera info for the HDR video check", exception)
            null
        } ?: return false

        return DynamicRange.HLG_10_BIT in
                Recorder.getVideoCapabilities(cameraInfo).supportedDynamicRanges
    }

    // Whether the camera the next bind will use can write Ultra HDR JPEGs. Photo output only: the
    // video snapshot path and the vendor extensions keep plain JPEG.
    fun isUltraHdrSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        if (currentMode.extensionMode != ExtensionMode.NONE) return false

        val cameraInfo = try {
            cameraProvider?.getCameraInfo(
                CameraSelector.Builder().requireLensFacing(lensFacing).build()
            )
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Unable to resolve camera info for the Ultra HDR check", exception)
            null
        } ?: return false

        return ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR in
                ImageCapture.getImageCaptureCapabilities(cameraInfo).supportedOutputFormats
    }

    var enableZsl: Boolean
        get() {
            return commonPref.getBoolean(
                SettingValues.Key.ENABLE_ZSL,
                SettingValues.Default.ENABLE_ZSL
            )
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.ENABLE_ZSL, value)
            editor.apply()
        }

    var saveImageAsPreviewed: Boolean
        get() {
            return commonPref.getBoolean(
                SettingValues.Key.SAVE_IMAGE_AS_PREVIEW,
                SettingValues.Default.SAVE_IMAGE_AS_PREVIEW
            )
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.SAVE_IMAGE_AS_PREVIEW, value)
            editor.apply()
        }

    var saveVideoAsPreviewed: Boolean
        get() {
            return commonPref.getBoolean(
                SettingValues.Key.SAVE_VIDEO_AS_PREVIEW,
                SettingValues.Default.SAVE_VIDEO_AS_PREVIEW
            )
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(SettingValues.Key.SAVE_VIDEO_AS_PREVIEW, value)
            editor.apply()
        }

    var storageLocation: String
        get() {
            return commonPref.getString(
                SettingValues.Key.STORAGE_LOCATION,
                SettingValues.Default.STORAGE_LOCATION
            )!!
        }
        set(value) {
            val cur = storageLocation
            if (cur != SettingValues.Default.STORAGE_LOCATION) {
                CapturedItems.savePreviousSafTree(Uri.parse(cur), commonPref)
            }

            val editor = commonPref.edit()
            editor.putString(SettingValues.Key.STORAGE_LOCATION, value)
            editor.apply()

            // Strictly after the write: the tree being picked only becomes tracked once it is the
            // stored location, and re-picking a tree that savePreviousSafTree() just pushed off the
            // tail of the tracked list would otherwise have its grant revoked out from under it.
            CapturedItems.releaseUntrackedSafTrees(mActivity, commonPref)
        }

    var photoQuality: Int
        get() {
            return commonPref.getInt(
                SettingValues.Key.PHOTO_QUALITY,
                SettingValues.Default.PHOTO_QUALITY
            )
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putInt(SettingValues.Key.PHOTO_QUALITY, value)
            editor.apply()
        }

    var gSuggestions: Boolean
        get() {
            return commonPref.getBoolean(
                SettingValues.Key.GYROSCOPE_SUGGESTIONS,
                SettingValues.Default.GYROSCOPE_SUGGESTIONS
            )
        }
        set(value) {
            val editor = commonPref.edit()
            editor.putBoolean(
                SettingValues.Key.GYROSCOPE_SUGGESTIONS,
                value
            )
            editor.apply()
        }

    private var zslSupported: Boolean? = null

    // A camera session of Vcam's own has no CameraX camera to ask
    val isZslSupported: Boolean
        get() = zslSupported
            ?: camera?.cameraInfo?.isZslSupported?.also { zslSupported = it }
            ?: false

    // Whether the EIS toggle has anything to act on. Stabilization is only ever requested through
    // the feature group (see startCamera), which in turn needs the platform to be able to verify
    // feature combinations, so a camera that can stabilize is not on its own enough: where the
    // group cannot be used nothing applies EIS, and offering the toggle there is offering a
    // control that does nothing.
    fun canApplyVideoStabilization(): Boolean {
        return canVerifyFeatureCombinations() && isVideoStabilizationSupported()
    }

    private fun isVideoStabilizationSupported(): Boolean {
        // The toggle asks for both kinds of stabilization (see the preferred feature group in
        // startCamera), preferring the preview kind and falling back to the recording-only kind,
        // so it is meaningful whenever either one is available. Testing only the recorder
        // capability both hid the toggle on cameras that can stabilize the preview but not the
        // recording, and offered it on cameras where only the recorder can stabilize - where
        // the bind used to ask exclusively for preview stabilization, leaving the toggle with
        // nothing to do.
        return isPreviewStabilizationSupported() || isRecorderStabilizationSupported()
    }

    private fun isPreviewStabilizationSupported(): Boolean {
        return Preview.getPreviewCapabilities(getCurrentCameraInfo()).isStabilizationSupported
    }


    private fun isRecorderStabilizationSupported(): Boolean {
        return Recorder.getVideoCapabilities(getCurrentCameraInfo()).isStabilizationSupported
    }

    fun shouldShowGyroscope(): Boolean {
        return isInPhotoMode && gSuggestions
    }

    private val isInPhotoMode: Boolean
        get() {
            return !(isQRMode || isVideoMode)
        }

    val isInCaptureMode: Boolean
        get() {
            return mActivity is CaptureActivity
        }

    private fun saveLastCapturedItem(item: CapturedItem, editor: SharedPreferences.Editor) {
        editor.putInt(SettingValues.Key.LAST_CAPTURED_ITEM_TYPE, item.type)
        editor.putString(SettingValues.Key.LAST_CAPTURED_ITEM_DATE_STRING, item.dateString)
        editor.putString(SettingValues.Key.LAST_CAPTURED_ITEM_URI, item.uri.toString())
    }

    fun updateLastCapturedItem(item: CapturedItem) {
        commonPref.edit {
            saveLastCapturedItem(item, this)
        }

        if (mActivity is SecureMainActivity) {
            // previous call updated ephemeral SharedPreferences that won't be accessible by the
            // "regular" MainActivity
            mActivity.applicationContext.getSharedPreferences(
                COMMON_SHARED_PREFS_NAME,
                Context.MODE_PRIVATE
            ).edit {
                saveLastCapturedItem(item, this)
            }
        }

        lastCapturedItem = item
    }

    /**
     * Swaps a last captured item that is gone for [item], or for none. Only a screen that sees
     * every item may [save] it, as the saved one has to be the newest of them all.
     */
    fun replaceLastCapturedItem(item: CapturedItem?, save: Boolean) {
        if (save) {
            commonPref.edit {
                if (item != null) {
                    saveLastCapturedItem(item, this)
                } else {
                    remove(SettingValues.Key.LAST_CAPTURED_ITEM_TYPE)
                    remove(SettingValues.Key.LAST_CAPTURED_ITEM_DATE_STRING)
                    remove(SettingValues.Key.LAST_CAPTURED_ITEM_URI)
                }
            }
        }

        lastCapturedItem = item
    }

    var requireLocation: Boolean = false
        get() {
            return mActivity.settingsDialog.locToggle.isChecked
        }
        set(value) {
            mActivity.locationCamConfigChanged(value)

            // A permission result is delivered before the first onResume of an activity the system
            // recreated, so this can run before startCamera() has picked the prefs for a mode
            if (::modePref.isInitialized) {
                modePref.edit {
                    putBoolean(SettingValues.Key.GEO_TAGGING, value)
                }
            }

            mActivity.settingsDialog.locToggle.isChecked = value

            field = value
        }

    var selfIlluminate: Boolean
        get() {
            return modePref.getBoolean(
                SettingValues.Key.SELF_ILLUMINATION,
                SettingValues.Default.SELF_ILLUMINATION
            )
                    && lensFacing == CameraSelector.LENS_FACING_FRONT
        }
        set(value) {
            modePref.edit {
                putBoolean(SettingValues.Key.SELF_ILLUMINATION, value)
            }

            mActivity.settingsDialog.selfIlluminationToggle.isChecked = value
            mActivity.settingsDialog.selfIllumination()
        }

    private fun getString(@StringRes id: Int) = mActivity.getString(id)

    fun setQRScanningFor(format: String, selected: Boolean) {

        val formatSRep = "${SettingValues.Key.SCAN}_$format"

        commonPref.edit {
            putBoolean(formatSRep, selected)
        }

        if (selected) {
            if (BarcodeFormat.valueOf(format) !in allowedFormats) {
                allowedFormats.add(BarcodeFormat.valueOf(format))
            }
        } else {
            if (allowedFormats.size == 1) {
                mActivity.showMessage(
                    getString(R.string.no_barcode_selected)
                )
            } else {
                allowedFormats.remove(BarcodeFormat.valueOf(format))
            }
        }

        qrAnalyzer?.refreshHints()
    }

    fun reloadSettings() {
        // pref config needs to be created
        modePref.edit {
            if (!modePref.contains(SettingValues.Key.FLASH_MODE)) {
                putInt(SettingValues.Key.FLASH_MODE, SettingValues.Default.FLASH_MODE)
            }

            if (!modePref.contains(SettingValues.Key.GEO_TAGGING)) {
                putBoolean(SettingValues.Key.GEO_TAGGING, SettingValues.Default.GEO_TAGGING)
            }

            if (isVideoMode) {
                mActivity.settingsDialog.reloadQualities()
            }

            if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                if (!modePref.contains(SettingValues.Key.SELF_ILLUMINATION)) {
                    putBoolean(
                        SettingValues.Key.SELF_ILLUMINATION,
                        SettingValues.Default.SELF_ILLUMINATION
                    )
                }
            }
        }

        flashMode = modePref.getInt(
            SettingValues.Key.FLASH_MODE,
            SettingValues.Default.FLASH_MODE
        )

        // A stored "on" is written before a permission request resolves, and it outlives a later
        // revocation, so it cannot be asserted on its own: doing so opened a permission dialog on
        // startup that the user never asked for. Coercing it here settles the stale value through
        // the setter, and leaves every dialog in the app originating from an explicit toggle.
        requireLocation = modePref.getBoolean(
            SettingValues.Key.GEO_TAGGING,
            SettingValues.Default.GEO_TAGGING
        ) && !(mActivity.applicationContext as App).shouldAskForLocationPermission()

        selfIlluminate = modePref.getBoolean(
            SettingValues.Key.SELF_ILLUMINATION,
            SettingValues.Default.SELF_ILLUMINATION
        )

        mActivity.settingsDialog.showOnlyRelevantSettings()
    }

    fun loadSettings() {

        // Create common config. if it's not created
        val editor = commonPref.edit()

        if (!commonPref.contains(SettingValues.Key.CAMERA_SOUNDS)) {
            editor.putBoolean(SettingValues.Key.CAMERA_SOUNDS, SettingValues.Default.CAMERA_SOUNDS)
        }

        // Note: This is a workaround to keep save image/video as previewed 'on' by 
        // default starting from v73 and 'off' by default for versions before that
        //
        // If its not a fresh install (before v73)
        if (commonPref.contains(SettingValues.Key.SAVE_IMAGE_AS_PREVIEW)) {
            // If save video as previewed was not previously set
            if (!commonPref.contains(SettingValues.Key.SAVE_VIDEO_AS_PREVIEW)) {
                // Explicitly set the value for this setting as false for them
                // to ensure consistent behavior
                editor.putBoolean(
                    SettingValues.Key.SAVE_VIDEO_AS_PREVIEW,
                    false
                )
            }
        } else {
            editor.putBoolean(
                SettingValues.Key.SAVE_IMAGE_AS_PREVIEW,
                SettingValues.Default.SAVE_IMAGE_AS_PREVIEW
            )

            editor.putBoolean(
                SettingValues.Key.SAVE_VIDEO_AS_PREVIEW,
                SettingValues.Default.SAVE_VIDEO_AS_PREVIEW
            )
        }

        if (!commonPref.contains(SettingValues.Key.GRID)) {
            // Index for Grid.values() Default: NONE
            editor.putInt(SettingValues.Key.GRID, SettingValues.Default.GRID_TYPE_INDEX)
        }

        if (!commonPref.contains(SettingValues.Key.FOCUS_TIMEOUT)) {
            editor.putString(SettingValues.Key.FOCUS_TIMEOUT, SettingValues.Default.FOCUS_TIMEOUT)
        }

        migrateFromLegacyPhotoQuality()

        if (!commonPref.contains(SettingValues.Key.INCLUDE_AUDIO)) {
            editor.putBoolean(
                SettingValues.Key.INCLUDE_AUDIO,
                SettingValues.Default.INCLUDE_AUDIO
            )
        }

        if (!commonPref.contains(SettingValues.Key.ENABLE_EIS)) {
            editor.putBoolean(
                SettingValues.Key.ENABLE_EIS,
                SettingValues.Default.ENABLE_EIS
            )
        }

        if (!commonPref.contains(SettingValues.Key.ULTRA_HDR)) {
            editor.putBoolean(
                SettingValues.Key.ULTRA_HDR,
                SettingValues.Default.ULTRA_HDR
            )
        }

        if (!commonPref.contains(SettingValues.Key.NATURAL_PROCESSING)) {
            editor.putBoolean(
                SettingValues.Key.NATURAL_PROCESSING,
                SettingValues.Default.NATURAL_PROCESSING
            )
        }

        if (!commonPref.contains(SettingValues.Key.PHOTOFOTO_HDR)) {
            editor.putBoolean(
                SettingValues.Key.PHOTOFOTO_HDR,
                SettingValues.Default.PHOTOFOTO_HDR
            )
        }

        if (!commonPref.contains(SettingValues.Key.SAMSUNG_TAGS)) {
            editor.putBoolean(
                SettingValues.Key.SAMSUNG_TAGS,
                SettingValues.Default.SAMSUNG_TAGS
            )
        }

        if (!commonPref.contains(SettingValues.Key.VCAM_WHITE_BALANCE)) {
            editor.putBoolean(
                SettingValues.Key.VCAM_WHITE_BALANCE,
                SettingValues.Default.VCAM_WHITE_BALANCE
            )
        }

        if (!commonPref.contains(SettingValues.Key.NPU_DENOISE)) {
            editor.putBoolean(
                SettingValues.Key.NPU_DENOISE,
                SettingValues.Default.NPU_DENOISE
            )
        }

        if (!commonPref.contains(SettingValues.Key.SAM_ENGINE)) {
            editor.putBoolean(
                SettingValues.Key.SAM_ENGINE,
                SettingValues.Default.SAM_ENGINE
            )
        }

        if (!commonPref.contains(SettingValues.Key.PHOTON_LOW_HDR)) {
            editor.putBoolean(
                SettingValues.Key.PHOTON_LOW_HDR,
                SettingValues.Default.PHOTON_LOW_HDR
            )
        }

        if (!commonPref.contains(SettingValues.Key.RUST_RENDER)) {
            editor.putBoolean(
                SettingValues.Key.RUST_RENDER,
                SettingValues.Default.RUST_RENDER
            )
        }

        if (!commonPref.contains(SettingValues.Key.PERSISTENT_SESSION)) {
            editor.putBoolean(
                SettingValues.Key.PERSISTENT_SESSION,
                SettingValues.Default.PERSISTENT_SESSION
            )
        }

        if (!commonPref.contains(SettingValues.Key.PHOTON_LOW_LATENCY)) {
            editor.putBoolean(
                SettingValues.Key.PHOTON_LOW_LATENCY,
                SettingValues.Default.PHOTON_LOW_LATENCY
            )
        }

        if (!commonPref.contains(SettingValues.Key.HDR_VIDEO)) {
            editor.putBoolean(
                SettingValues.Key.HDR_VIDEO,
                SettingValues.Default.HDR_VIDEO
            )
        }

        if (!commonPref.contains(SettingValues.Key.FPS_60)) {
            editor.putBoolean(
                SettingValues.Key.FPS_60,
                SettingValues.Default.FPS_60
            )
        }

        if (!commonPref.contains(SettingValues.Key.ASPECT_RATIO)) {
            editor.putInt(
                SettingValues.Key.ASPECT_RATIO,
                SettingValues.Default.ASPECT_RATIO
            )
        }

        if (!commonPref.contains(SettingValues.Key.SCAN_ALL_CODES)) {
            editor.putBoolean(
                SettingValues.Key.SCAN_ALL_CODES,
                SettingValues.Default.SCAN_ALL_CODES
            )
        }

        val qrRep = "${SettingValues.Key.SCAN}_${BarcodeFormat.QR_CODE.name}"

        if (!commonPref.contains(qrRep)) {
            for (format in BarcodeFormat.values()) {
                val formatSRep = "${SettingValues.Key.SCAN}_${format.name}"

                editor.putBoolean(
                    formatSRep,
                    false
                )
            }

            editor.putBoolean(
                qrRep,
                true
            )
        }


        editor.apply()

        gridType = GridType.values()[commonPref.getInt(
            SettingValues.Key.GRID,
            SettingValues.Default.GRID_TYPE_INDEX
        )]

        mActivity.settingsDialog.updateGridToggleUI()

        commonPref.getString(SettingValues.Key.FOCUS_TIMEOUT, SettingValues.Default.FOCUS_TIMEOUT)
            ?.let {
                mActivity.settingsDialog.updateFocusTimeout(it)
            }

        aspectRatio = commonPref.getInt(
            SettingValues.Key.ASPECT_RATIO,
            SettingValues.Default.ASPECT_RATIO
        )

        includeAudio = commonPref.getBoolean(
            SettingValues.Key.INCLUDE_AUDIO,
            SettingValues.Default.INCLUDE_AUDIO
        )

        enableEIS = commonPref.getBoolean(
            SettingValues.Key.ENABLE_EIS,
            SettingValues.Default.ENABLE_EIS
        )

        naturalProcessing = commonPref.getBoolean(
            SettingValues.Key.NATURAL_PROCESSING,
            SettingValues.Default.NATURAL_PROCESSING
        )

        photofotoHdr = commonPref.getBoolean(
            SettingValues.Key.PHOTOFOTO_HDR,
            SettingValues.Default.PHOTOFOTO_HDR
        )

        samsungTags = commonPref.getBoolean(
            SettingValues.Key.SAMSUNG_TAGS,
            SettingValues.Default.SAMSUNG_TAGS
        )

        vcamWhiteBalance = commonPref.getBoolean(
            SettingValues.Key.VCAM_WHITE_BALANCE,
            SettingValues.Default.VCAM_WHITE_BALANCE
        )

        npuDenoise = commonPref.getBoolean(
            SettingValues.Key.NPU_DENOISE,
            SettingValues.Default.NPU_DENOISE
        )

        samEngine = commonPref.getBoolean(
            SettingValues.Key.SAM_ENGINE,
            SettingValues.Default.SAM_ENGINE
        )

        photonLowHdr = commonPref.getBoolean(
            SettingValues.Key.PHOTON_LOW_HDR,
            SettingValues.Default.PHOTON_LOW_HDR
        )

        rustRender = commonPref.getBoolean(
            SettingValues.Key.RUST_RENDER,
            SettingValues.Default.RUST_RENDER
        )

        photonLowLatency = commonPref.getBoolean(
            SettingValues.Key.PHOTON_LOW_LATENCY,
            SettingValues.Default.PHOTON_LOW_LATENCY
        )

        persistentSession = commonPref.getBoolean(
            SettingValues.Key.PERSISTENT_SESSION,
            SettingValues.Default.PERSISTENT_SESSION
        )
        mActivity.settingsDialog.persistentSessionToggle.isChecked = persistentSession

        ultraHdr = commonPref.getBoolean(
            SettingValues.Key.ULTRA_HDR,
            SettingValues.Default.ULTRA_HDR
        )

        seamlessSwitch = commonPref.getBoolean(
            SettingValues.Key.SEAMLESS_SWITCH,
            SettingValues.Default.SEAMLESS_SWITCH
        )

        lowLightBoost = commonPref.getBoolean(
            SettingValues.Key.LOW_LIGHT_BOOST,
            SettingValues.Default.LOW_LIGHT_BOOST
        )

        rawDng = commonPref.getBoolean(
            SettingValues.Key.RAW_DNG,
            SettingValues.Default.RAW_DNG
        )

        slowMotion = commonPref.getBoolean(
            SettingValues.Key.SLOW_MOTION,
            SettingValues.Default.SLOW_MOTION
        )

        hdrVideo = commonPref.getBoolean(
            SettingValues.Key.HDR_VIDEO,
            SettingValues.Default.HDR_VIDEO
        )

        fps60 = commonPref.getBoolean(
            SettingValues.Key.FPS_60,
            SettingValues.Default.FPS_60
        )

        allowedFormats.clear()

        for (format in BarcodeFormat.values()) {
            val formatSRep = "${SettingValues.Key.SCAN}_${format.name}"

            val isEnabled = commonPref.getBoolean(
                formatSRep,
                false
            )

            if (isEnabled) {
                if (format !in allowedFormats) {
                    allowedFormats.add(format)
                }

                if (format == BarcodeFormat.QR_CODE) {
                    mActivity.qrToggle.isSelected = true
                }

                if (format == BarcodeFormat.AZTEC) {
                    mActivity.azToggle.isSelected = true
                }

                if (format == BarcodeFormat.PDF_417) {
                    mActivity.cBToggle.isSelected = true
                }

                if (format == BarcodeFormat.DATA_MATRIX) {
                    mActivity.dmToggle.isSelected = true
                }
            }
        }

        qrAnalyzer?.refreshHints()
    }

    var waitForFocusLock: Boolean
        get() {
            return commonPref.getBoolean(
                SettingValues.Key.WAIT_FOR_FOCUS_LOCK,
                SettingValues.Default.WAIT_FOR_FOCUS_LOCK
            )
        }
        set(value) {
            commonPref.edit {
                putBoolean(SettingValues.Key.WAIT_FOR_FOCUS_LOCK, value)
            }
        }

    var selectHighestResolution: Boolean
        get() {
            return commonPref.getBoolean(
                SettingValues.Key.SELECT_HIGHEST_RESOLUTION,
                SettingValues.Default.SELECT_HIGHEST_RESOLUTION
            )
        }
        set(value) {
            commonPref.edit {
                putBoolean(SettingValues.Key.SELECT_HIGHEST_RESOLUTION, value)
            }
        }

    fun migrateFromLegacyPhotoQuality() {
        // If emphasis on quality/optimization was previously set by the user
        if (commonPref.contains(SettingValues.Key.EMPHASIS_ON_QUALITY)) {
            // If the photo quality key has not previously been set
            if (!commonPref.contains(SettingValues.Key.PHOTO_QUALITY)) {
                val optimizeForQuality =
                    commonPref.getBoolean(SettingValues.Key.EMPHASIS_ON_QUALITY, false)

                photoQuality = if (optimizeForQuality) {
                    100
                } else {
                    95
                }
            }

            // Remove the key to avoid re-execution of the above code
            commonPref.edit {
                remove(SettingValues.Key.EMPHASIS_ON_QUALITY)
            }
        }

        if (photoQuality == 0) {
            photoQuality = 95;
        }
    }


    fun toggleTorchState() {
        isTorchOn = !isTorchOn
    }

    fun toggleFlashMode() {
        if (isFlashAvailable) {

            flashMode = when (flashMode) {
                ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_ON
                ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_AUTO
                else -> ImageCapture.FLASH_MODE_OFF
            }

        } else if (isScreenFlashAvailable) {
            flashMode = if (flashMode == ImageCapture.FLASH_MODE_SCREEN) {
                ImageCapture.FLASH_MODE_OFF
            } else {
                ImageCapture.FLASH_MODE_SCREEN
            }
        } else {
            mActivity.showMessage(
                getString(R.string.flash_unavailable_in_selected_mode)
            )
        }
    }

    fun toggleAspectRatio() {
        aspectRatio = if (aspectRatio == AspectRatio.RATIO_16_9) {
            AspectRatio.RATIO_4_3
        } else {
            AspectRatio.RATIO_16_9
        }
        startCamera(true)
    }

    private fun getCurrentCameraInfo(): CameraInfo {
        return cameraProvider!!.getCameraInfo(cameraSelector)
    }

    fun toggleCameraSelector() {

        // Manually switch to the opposite lens facing
        lensFacing =
            if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT
            else
                CameraSelector.LENS_FACING_BACK


        // Test whether the new lens facing is supported by the current device
        // If it is supported then restart the camera with the new configuration
        if (isLensFacingSupported(lensFacing)) {
            startCamera(true)
        } else {
            // Else revert back to the old facing (while displaying an error message
            // to the user)
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                mActivity.showMessage(getString(R.string.rear_camera_unavailable))
                CameraSelector.LENS_FACING_FRONT
            } else {
                mActivity.showMessage(getString(R.string.front_camera_unavailable))
                CameraSelector.LENS_FACING_BACK
            }
        }

    }

    // onResume() asks twice before the provider has arrived. A second round would bind the
    // camera a second time, so it only records that it wanted a forced start.
    private var providerRequested = false
    private var providerRequestForced = false

    fun initializeCamera(forced: Boolean = false) {
        if (cameraProvider != null) {
            startCamera(forced = forced)
            return
        }
        providerRequestForced = providerRequestForced || forced
        if (providerRequested) return
        providerRequested = true
        val cameraProviderFuture = ProcessCameraProvider.getInstance(mActivity)

        cameraProviderFuture.addListener(fun() {
            val provider: ProcessCameraProvider
            try {
                provider = cameraProviderFuture.get()
            } catch (e: ExecutionException) {
                providerRequested = false
                mActivity.showMessage(mActivity.getString(R.string.camera_provider_init_failure))
                return
            }

            if (provider !== probedCameraProvider) {
                // A different provider instance means the camera stack was reinitialized:
                // extension verdicts probed through the previous instance (including bind-time
                // blacklists, see startCamera) describe vendor state that no longer exists.
                extensionUsability.clear()
                snapshotDropReason.clear()
                probedCameraProvider = provider
            }
            cameraProvider = provider

            // Manually switch to the other lens facing (if the default lens facing isn't
            // supported for the current device)
            if (!isLensFacingSupported(lensFacing)) {
                lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                    CameraSelector.LENS_FACING_FRONT
                } else {
                    CameraSelector.LENS_FACING_BACK
                }
            }

            // Asking the vendor for its extensions took 1.1 s of a cold start on the S25 Ultra,
            // which has none. Only a mode that is made of an extension has to wait for the answer;
            // for any other the camera starts now and the tabs are refreshed when it arrives.
            val waitForExtensions = currentMode.extensionMode != ExtensionMode.NONE
            if (!waitForExtensions) {
                startCamera(forced = providerRequestForced)
            }
            val onExtensionsSettled = {
                if (waitForExtensions) {
                    startCamera(forced = providerRequestForced)
                } else if ((camera != null || burstSession != null) && !mActivity.isDestroyed) {
                    loadTabs()
                }
            }

            // Despite the name, getInstanceAsync() runs its one-time initialization body
            // synchronously on the calling thread, and that body asks the vendor's extensions
            // proxy service for each camera's advertised extensions until it finds one that has
            // any -- measured at a handful of binder round trips on the main thread during
            // startup on a Pixel 7 Pro. Call it from a short-lived thread instead; only the
            // listener has to run on the main thread, for the field write and what follows it.
            thread {
                try {
                    val extensionsManagerFuture =
                        ExtensionsManager.getInstanceAsync(mActivity, provider)

                    extensionsManagerFuture.addListener({
                        try {
                            extensionsManager = extensionsManagerFuture.get()
                        } catch (e: ExecutionException) {
                            mActivity.showMessage(mActivity.getString(R.string.extensions_manager_init_failure))
                        }
                        onExtensionsSettled()
                    }, ContextCompat.getMainExecutor(mActivity))
                } catch (e: Exception) {
                    // getInstanceAsync() runs its initialization synchronously (see above), so it
                    // -- or addListener -- can throw right here on this background thread, where an
                    // escaping exception would crash the process and, worse, leave an extension
                    // mode never started because the listener never runs. Recover exactly as the
                    // future-failure path does: report it and carry on without extensions, on the
                    // main thread.
                    Log.e(TAG, "Extensions manager initialization failed", e)
                    ContextCompat.getMainExecutor(mActivity).execute {
                        mActivity.showMessage(mActivity.getString(R.string.extensions_manager_init_failure))
                        onExtensionsSettled()
                    }
                }
            }
        }, ContextCompat.getMainExecutor(mActivity))
    }

    // ExtensionsManager.isExtensionAvailable() answers from CameraExtensionCharacteristics'
    // static advertisement data. Actually *binding* an advertised extension additionally makes
    // CameraX initialize a Camera2ExtensionsVendorExtender, which calls into the vendor's
    // advanced extender over binder. Some vendors advertise a mode there and then throw from
    // that init - Pixels raise "Framework size list map not supported in pixel path"
    // - which used to kill the process from inside bindToLifecycle(). CameraX 1.6 removed the
    // legacy OEM extender path, so there is no longer a working fallback on those devices and the
    // only safe option is to stop offering the mode.
    //
    // getCameraInfo() performs exactly the same vendor init that bindToLifecycle() does, so it is
    // a faithful probe. Verdicts are cached (extensionUsability) because every step of the probe
    // -- including the availability query, see probeExtension -- costs a binder round trip. A
    // negative verdict is only cached when the failure is known to be persistent: caching a
    // transient probe failure would make the mode's tab vanish for the rest of the process
    // lifetime over a condition that clears seconds later.
    //
    // The cache is read and written on the main thread only, which is also what keeps the two
    // activities that can share it (a secure session over a running one) from racing each other.
    // probeExtension() itself also runs on the probe thread that loadTabs() spawns, but its
    // results come back through the main executor.
    //
    // true/false is a verdict that is safe to cache; null is a failure that may be transient
    // and must not be (see extensionUsability above). The provider and manager are parameters
    // rather than the fields because this also runs off the main thread, where the fields could
    // be swapped out mid-probe.
    private fun probeExtension(
        provider: ProcessCameraProvider,
        em: ExtensionsManager,
        selector: CameraSelector,
        extensionMode: Int,
    ): Boolean? {
        // What the vendor advertises is as static as the vendor init verdict below, so a
        // negative answer is cached the same way -- notably, isExtensionAvailable() is *not*
        // the cheap in-process lookup it appears to be: on Android 17 every call costs a round
        // trip to the vendor's extensions proxy service, which is exactly the kind of work this
        // probe exists to keep off the main thread (see loadTabs). It sits inside the try below so
        // that a transient failure of that round trip is treated like any other -- returning null
        // to retry later -- rather than propagating out: on the background probe thread an escaping
        // exception would strand the round with extensionProbesInFlight still set, blocking every
        // later tab refresh.
        return try {
            when {
                !em.isExtensionAvailable(selector, extensionMode) -> false
                else -> {
                    provider.getCameraInfo(
                        em.getExtensionEnabledCameraSelector(selector, extensionMode)
                    )
                    true
                }
            }
        } catch (e: UnsupportedOperationException) {
            // The signature of a vendor extender that advertises the mode and then throws from
            // its own init (Pixels: "Framework size list map not supported in pixel path").
            // Nothing about it changes within a process lifetime, so this verdict is safe to
            // remember.
            Log.w(TAG, "Extension mode $extensionMode is advertised but unusable here", e)
            false
        } catch (e: Exception) {
            // Anything else may be transient — the camera service restarting, the camera briefly
            // held by another process. Fail this probe but leave the cache alone so the mode is
            // offered again once the underlying condition clears.
            Log.w(TAG, "Probing extension mode $extensionMode failed, will retry later", e)
            null
        }
    }

    private fun isExtensionUsable(
        selector: CameraSelector,
        lensFacing: Int,
        extensionMode: Int,
        probeOnMiss: Boolean = true,
    ): Boolean {
        if (extensionMode == ExtensionMode.NONE) return true

        val em = extensionsManager ?: return false
        val provider = cameraProvider ?: return false

        val key = lensFacing to extensionMode
        extensionUsability[key]?.let { return it }

        if (!probeOnMiss) return false

        // A background probe round (loadTabs) may already be asking the vendor about this very
        // key. Probing inline here would run a second synchronous vendor round trip on the main
        // thread and race that round's verdict write. While a round is in flight, treat the miss
        // as "unusable for now"; the round fills the cache and the next rebind/tab refresh picks
        // up the real verdict. The inline probe stays for the not-in-flight cold case, where it is
        // the only path to a verdict.
        if (extensionProbesInFlight) return false

        val verdict = probeExtension(provider, em, selector, extensionMode) ?: return false
        extensionUsability[key] = verdict
        return verdict
    }

    // Whether CameraX's feature-group resolution can actually *verify* feature combinations on
    // the current camera. The resolver (DefaultFeatureGroupResolver) keeps a candidate
    // combination only when the platform confirms it, and it treats "could not check" exactly
    // like "verified unsupported": below API 35 CameraX substitutes a no-op feature-combination
    // query whose isSupported() is unconditionally false (CameraSurfaceAdapter), and on API 35+
    // a HAL that does not implement the session-configuration query answers UNKNOWN, which is
    // folded into false as well (camera-pipe ConfigQueryResult). On such a camera, combinations
    // the device records fine every day resolve down to little or nothing: the stored video
    // quality is silently ignored (setQualitySelector must not be called while a feature group
    // is in use, see startCamera) and the divergence notice asserts unsupportedness that was
    // never actually verified. So the feature-group path is only taken when the platform can
    // genuinely answer, and startCamera otherwise falls back to the pre-1.6 configuration APIs,
    // which never drop the chosen quality.
    //
    // The per-camera INFO_SESSION_CONFIGURATION_QUERY_VERSION characteristic is what the
    // platform's answers ultimately hinge on (CameraDeviceSetup exists only for cameras
    // reporting >= 35 there), so it is checked in addition to the API level. This deliberately
    // mirrors CameraX's own SDK_INT >= 35 gate — which upstream may still move, see b/417839748
    // — plus the HAL capability that gate cannot see; re-check both on CameraX updates.
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun canVerifyFeatureCombinations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return false

        val cameraInfo = try {
            cameraProvider?.getCameraInfo(cameraSelector) ?: return false
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Unable to resolve camera info for feature combination gate", exception)
            return false
        }

        val queryVersion = try {
            Camera2CameraInfo.from(cameraInfo).getCameraCharacteristic(
                CameraCharacteristics.INFO_SESSION_CONFIGURATION_QUERY_VERSION
            )
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Camera info carries no camera2 characteristics", exception)
            null
        }

        return (queryVersion ?: 0) >= Build.VERSION_CODES.VANILLA_ICE_CREAM
    }

    // Maps the user-chosen video quality to the equivalent groupable feature, for use when a
    // feature group is passed to SessionConfig (see startCamera). Quality.HIGHEST has no
    // groupable equivalent and is resolved to the highest quality the current camera supports,
    // mirroring what QualitySelector.from(Quality.HIGHEST) would have selected.
    private fun videoQualityAsGroupableFeature(): GroupableFeature? {
        val quality = if (videoQuality == Quality.HIGHEST) {
            val cameraInfo = try {
                cameraProvider?.getCameraInfo(cameraSelector) ?: return null
            } catch (exception: IllegalArgumentException) {
                Log.w(TAG, "Unable to resolve camera info for quality lookup", exception)
                return null
            }
            Recorder.getVideoCapabilities(cameraInfo)
                .getSupportedQualities(DynamicRange.SDR)
                .firstOrNull() ?: return null
        } else {
            videoQuality
        }

        return when (quality) {
            Quality.UHD -> GroupableFeatures.UHD_RECORDING
            Quality.FHD -> GroupableFeatures.FHD_RECORDING
            Quality.HD -> GroupableFeatures.HD_RECORDING
            Quality.SD -> GroupableFeatures.SD_RECORDING
            else -> {
                // Not fatal: startCamera() then requests no quality feature at all and the
                // quality is left to Recorder's default selector. Worth a log because it means
                // the user's explicit choice is silently not being asked for.
                Log.w(TAG, "No groupable feature equivalent for video quality $quality")
                null
            }
        }
    }

    // The quality labels shown in the settings spinner, so that a message about a quality can
    // name it exactly the way the user picked it (see SettingsDialog.getTitleFor).
    private fun describeQualityFeature(feature: GroupableFeature): String? = when (feature) {
        GroupableFeatures.UHD_RECORDING -> "2160p (UHD)"
        GroupableFeatures.FHD_RECORDING -> "1080p (FHD)"
        GroupableFeatures.HD_RECORDING -> "720p (HD)"
        GroupableFeatures.SD_RECORDING -> "480p (SD)"
        else -> null
    }

    // Avoids repeating an unchanged notice: startCamera() runs again on every tab switch,
    // settings change, camera flip and resume, and the outcome is usually the same each time.
    // Keyed by lens facing so that alternating between a fully-supported camera and a limited
    // one doesn't re-announce the limited camera's unchanged hardware fact on every flip: a
    // fully-satisfied bind clears only its own camera's entry, so the next divergence on that
    // camera is genuinely new information while the other camera's stays remembered.
    private val lastReportedDivergence = HashMap<Int, String>()

    // CameraX resolves a preferred feature group by dropping features until what is left is a
    // combination the camera actually supports, and it does so silently. This app only ever asks
    // for the video quality and the stabilization that the user selected, so a dropped feature
    // means a setting the UI still displays is not in effect. Say so rather than letting the
    // recording quietly disagree with the settings screen.
    //
    // What was asked for -- including which camera it was asked of -- is passed in rather than
    // read back from a field: the callback is delivered asynchronously, so a field could already
    // describe a later bind by the time this runs, and the message would then name settings (or
    // dedup against a camera) that this result never involved.
    private fun onFeaturesSelected(
        boundLensFacing: Int,
        requested: List<GroupableFeature>,
        qualityFeature: GroupableFeature?,
        selected: Set<GroupableFeature>,
    ) {
        // The full request-vs-result picture (including which stabilization feature, if any,
        // survived) is only ever logged, never shown: the lead wants EIS left silently in its
        // known state -- 4K keeps priority and stabilization is given up without a notice.
        Log.i(TAG, "Requested $requested but got $selected")

        val qualityLabel = qualityFeature?.let { describeQualityFeature(it) }
        // Only report a dropped quality that can be named: a message that can't say which
        // quality it means would be worse than the log line above.
        val droppedQuality = qualityLabel?.takeIf { qualityFeature !in selected }

        // A dropped quality is the only outcome worth a toast, and it is a genuine one: CameraX
        // tries the quality on its own before it tries either stabilization, and the preflight in
        // startCamera already gave up in-video snapshots wherever that would let the quality bind,
        // so a quality reported dropped here is one this camera cannot record at in the minimal
        // configuration either. Stabilization losses are deliberately not surfaced -- besides the
        // lead's no-EIS-messaging wish, a "stabilization unsupported" message would misattribute
        // the loss, because stabilization can be crowded out by the in-video snapshot stream
        // rather than by the quality.
        val hdrDropped = GroupableFeature.HDR_HLG10 in requested &&
                GroupableFeature.HDR_HLG10 !in selected
        val message = droppedQuality?.let {
            mActivity.getString(R.string.quality_unsupported, it)
        } ?: if (hdrDropped) {
            mActivity.getString(R.string.hdr_video_unavailable)
        } else if (GroupableFeature.FPS_60 in requested && GroupableFeature.FPS_60 !in selected &&
            !vendorFpsActive
        ) {
            mActivity.getString(R.string.fps_60_unavailable)
        } else {
            null
        }

        if (message == null) {
            lastReportedDivergence.remove(boundLensFacing)
            return
        }

        if (message != lastReportedDivergence[boundLensFacing]) {
            lastReportedDivergence[boundLensFacing] = message
            mActivity.showMessage(message)
        }
    }

    private fun isLensFacingSupported(lensFacing: Int): Boolean {
        var tCameraSelector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()

        // Vcam's own night mode needs nothing from the vendor
        val ownNight = currentMode == CameraMode.NIGHT && isBurstSupported(lensFacing)

        if (currentMode.extensionMode != ExtensionMode.NONE && !ownNight) {
            extensionsManager?.let { em ->
                if (!isExtensionUsable(tCameraSelector, lensFacing, currentMode.extensionMode))
                    return false

                try {
                    tCameraSelector = em.getExtensionEnabledCameraSelector(
                        tCameraSelector,
                        currentMode.extensionMode
                    )
                } catch (e: IllegalArgumentException) {
                    return false
                }
            }
        }

        return cameraProvider?.hasCamera(tCameraSelector) ?: false
    }

    // The camera id the Samsung camera app records 60 fps video on: a logical camera the HAL only
    // hands to apps that are allowed to see it. It is used only when CameraX lists it, so on a
    // device where it is hidden nothing changes. Photos and plain video keep the default camera.
    private var samsungVideoCameraId: String? = null
    private var visibleCameraIds = ""

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun CameraSelector.Builder.preferSamsungVideoCamera(
        videoSession: Boolean
    ): CameraSelector.Builder {
        samsungVideoCameraId = null
        if (!videoSession || !fps60 || !samsungTags || vendorFpsFailed) return this

        // The ProVisual logical camera first, then the main physical lens (rear) or the wide front
        // sensor (front), in that order of preference.
        val candidates = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            listOf("90", "3")
        } else {
            listOf("20", "56")
        }
        val visible = cameraProvider?.availableCameraInfos
            ?.map { Camera2CameraInfo.from(it).cameraId } ?: return this
        visibleCameraIds = visible.joinToString(",")
        Log.i(TAG, "Cameras CameraX can use: $visible")

        val wanted = candidates.firstOrNull { it in visible } ?: return this
        samsungVideoCameraId = wanted
        return addCameraFilter(Camera2Interop.getCameraFilterFromCameraId(wanted))
    }

    private var lastFps60Report: String? = null

    // Says what the 60 fps request resolved to, so a recording that still comes out at 30 fps can
    // be traced to the camera id or the vendor tags without a debugger.
    private fun reportFps60(tagCount: Int, useHdr: Boolean) {
        val report = mActivity.getString(
            R.string.fps_60_report,
            samsungVideoCameraId ?: "default",
            tagCount,
            if (useHdr) mActivity.getString(R.string.fps_60_hdr_off) else "",
            visibleCameraIds,
        )
        if (report == lastFps60Report) return
        lastFps60Report = report
        mActivity.showMessage(report)
    }

    // True while the current bind carries the Samsung 60 fps vendor tags; set once they have made
    // a session fail, so they stay off until the process restarts.
    private var vendorFpsActive = false
    private var vendorFpsFailed = false
    // The same for the photo tags
    private var samsungPhotoTagsActive = false
    private var samsungPhotoTagsFailed = false
    private var lastSamsungPhotoReport: String? = null

    private fun reportSamsungPhotoTags(tags: List<String>) {
        val report = if (tags.isEmpty()) {
            mActivity.getString(R.string.samsung_tags_none)
        } else {
            mActivity.getString(R.string.samsung_tags_photo, tags.joinToString(", "))
        }
        if (report == lastSamsungPhotoReport) return
        lastSamsungPhotoReport = report
        mActivity.showMessage(report)
    }

    private fun onCameraStateChanged(state: CameraState) {
        when {
            vendorFpsActive && (state.error?.code == CameraState.ERROR_STREAM_CONFIG ||
                    state.error?.code == CameraState.ERROR_OTHER_RECOVERABLE_ERROR) -> {
                Log.w(TAG, "Session failed with the Samsung 60 fps tags, retrying without them")
                vendorFpsActive = false
                vendorFpsFailed = true
                mActivity.showMessage(mActivity.getString(R.string.fps_60_vendor_failed))
                mActivity.runOnUiThread { startCamera(true) }
            }

            samsungPhotoTagsActive && (state.error?.code == CameraState.ERROR_STREAM_CONFIG ||
                    state.error?.code == CameraState.ERROR_OTHER_RECOVERABLE_ERROR) -> {
                Log.w(TAG, "Session failed with the Samsung photo tags, retrying without them")
                samsungPhotoTagsActive = false
                samsungPhotoTagsFailed = true
                mActivity.showMessage(mActivity.getString(R.string.samsung_tags_failed))
                mActivity.runOnUiThread { startCamera(true) }
            }

            state.type == CameraState.Type.OPEN -> boundCameraOpened = true

            // Closed on purpose
            state.type == CameraState.Type.CLOSED && state.error == null -> {
                boundCameraOpened = false
            }

            boundCameraOpened && state.error?.code == CameraState.ERROR_CAMERA_FATAL_ERROR -> {
                boundCameraOpened = false
                onCameraLost()
            }
        }
    }

    // Once a dead camera service is back, CameraX reopens the camera but can't stream into the old
    // preview surface, so the camera stays dead until a rebind with a new one
    private fun onCameraLost() {
        val lostCamera = camera ?: return
        Log.w(TAG, "Lost the camera, rebinding once it is available again")

        mActivity.updateLastFrame()

        if (mActivity.videoCapturer.isRecording) {
            val message = if (mActivity.videoCapturer.isStartPending) {
                R.string.recording_not_started_camera_lost
            } else {
                R.string.recording_stopped_camera_lost
            }
            mActivity.videoCapturer.stopRecording()
            mActivity.showMessage(message)
        }
        mActivity.imageCapturer.cancelPendingCaptureRequest()

        replacePreviewSurface = true

        val cameraId = try {
            Camera2CameraInfo.from(lostCamera.cameraInfo).cameraId
        } catch (e: IllegalArgumentException) {
            null
        }
        awaitCameraReturn(cameraId)
    }

    // Waits for this camera rather than any: CameraManager can still be reporting the dead
    // service's statuses, which have every camera available but the one that was open
    private fun awaitCameraReturn(cameraId: String?) {
        stopAwaitingCameraReturn()
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(id: String) {
                if (cameraId != null && id != cameraId) return
                stopAwaitingCameraReturn()
                // Otherwise resuming, or whatever unbound the camera, rebinds it
                val preview = preview ?: return
                if (mActivity.isStarted && cameraProvider?.isBound(preview) == true) {
                    startCamera(forced = true)
                }
            }
        }
        cameraReturnCallback = callback
        mActivity.getSystemService(CameraManager::class.java)
            .registerAvailabilityCallback(ContextCompat.getMainExecutor(mActivity), callback)
    }

    fun stopAwaitingCameraReturn() {
        val callback = cameraReturnCallback ?: return
        cameraReturnCallback = null
        mActivity.getSystemService(CameraManager::class.java)
            .unregisterAvailabilityCallback(callback)
    }

    // Resuming binds the camera afresh. Left bound, CameraX would first reopen it on start with the
    // old configuration, and the S25 Ultra spends about 0.3 s configuring those streams for
    // nothing. Only this activity's own bind is removed: another one may already be using the
    // provider by the time this one stops.
    fun releaseCamera() {
        closeBurstSession()
        burstSessionFailed = false
        val sessionConfig = boundSessionConfig ?: return
        // Only a bound camera takes viewfinder frames, and binding needs imageCapturer
        mActivity.imageCapturer.cancelViewfinderShot()
        boundSessionConfig = null
        combinedSession = false
        // Let go on purpose: a burst may take the camera from CameraX before it has closed it,
        // which CameraX would report as the camera lost. The next bind observes the state again.
        cameraStateSource?.removeObserver(cameraStateObserver)
        cameraStateSource = null
        boundCameraOpened = false
        cameraProvider?.unbind(sessionConfig)
    }

    // Start the camera with latest hard configuration
    @SuppressLint("RestrictedApi")
    fun startCamera(forced: Boolean = false, allowCombined: Boolean = true) {
        if ((!forced && (camera != null || burstSession != null)) || cameraProvider == null) return

        // CameraX retries the open until the camera service is back
        stopAwaitingCameraReturn()

        // Cancel any pending capture requests
        mActivity.imageCapturer.cancelPendingCaptureRequest()

        mActivity.exposureBar.hidePanel()
        modePref = mActivity.getSharedPreferences(currentMode.name, Context.MODE_PRIVATE)

        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = mActivity.display
            display?.rotation ?: @Suppress("DEPRECATION")
            mActivity.windowManager.defaultDisplay.rotation
        } else {
            // We don't really have any option here, but this initialization
            // ensures that the app doesn't break later when the below
            // deprecated option gets removed post Android R
            @Suppress("DEPRECATION")
            mActivity.windowManager.defaultDisplay.rotation
        }

        if (mActivity.isDestroyed || mActivity.isFinishing) return

        // Test whether the current lens facing is supported by the current device
        // If not then silently switch to the other lens facing
        // (Snackbar/popup message can be shown before startCamera is called
        // in specific cases of explicitly switching to another side or if
        // the camera is expected)
        if (!isLensFacingSupported(lensFacing)) {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
        }


        // Photo and video in one session (seamlessSwitch). Every use case is then built as the
        // video mode builds it, whichever of the two modes is current.
        val combined = allowCombined && wantsCombinedSession
        val videoSession = isVideoMode || combined
        combinedSession = false

        cameraSelector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            // The Samsung 60 fps camera is not asked for high-speed video
            .preferSamsungVideoCamera(videoSession && !(isVideoMode && slowMotion))
            .build()

        val builder = ImageCapture.Builder()

        // To use the last frame instead of showing a blank screen when
        // the camera that is being currently used gets unbind
        mActivity.updateLastFrame()

        mActivity.videoCapturer.abandonDeferredStart()

        cameraStateSource?.removeObserver(cameraStateObserver)
        cameraStateSource = null

        // Unbind/close all other camera(s) [if any]
        cameraProvider?.unbindAll()

        if (replacePreviewSurface) {
            replacePreviewSurface = false
            // PreviewView keeps its SurfaceView, and its surface, for a same-size rebind, and
            // hiding and showing it replaces the surface. A TextureView is new on every rebind.
            mActivity.previewView.children.filterIsInstance<SurfaceView>().forEach {
                it.visibility = View.INVISIBLE
                it.visibility = View.VISIBLE
            }
        }

        val extMode = currentMode.extensionMode
        var appliedExtension: Pair<Int, Int>? = null
        isPhotonBurst = false
        samsungPhotoTagsActive = false
        if (extMode != ExtensionMode.NONE) {
            val em = extensionsManager
            if (em != null && isExtensionUsable(cameraSelector, lensFacing, extMode)) {
                appliedExtension = lensFacing to extMode
                cameraSelector = em.getExtensionEnabledCameraSelector(cameraSelector, extMode)
            } else if (currentMode == CameraMode.NIGHT && isBurstSupported(lensFacing)) {
                isPhotonBurst = true
            } else {
                Log.e(TAG, "Mode $currentMode isn't available for this device")
            }
        }
        if (currentMode == CameraMode.PHOTOFOTO) {
            if (isBurstSupported(lensFacing)) {
                isPhotonBurst = true
            } else {
                Log.e(TAG, "This camera has no RAW output, PhotoFoto takes plain photos")
            }
        }

        closeBurstSession()
        if (isPhotonBurst && startBurstSession()) return

        val useCasesList = arrayListOf<UseCase>()

        val aspectRatioStrategy = AspectRatioStrategy(
            aspectRatio, AspectRatioStrategy.FALLBACK_RULE_AUTO
        )

        // CameraX 1.6.0's SessionConfig throws an IllegalArgumentException at construction time
        // if any use case configures a groupable feature through a non-groupable API while a
        // feature group is in use. Recorder.Builder.setQualitySelector() is such an API since
        // 1.6.0 introduced GroupableFeatures.*_RECORDING, so when EIS is requested through
        // GroupableFeature.PREVIEW_STABILIZATION (the only case where this app uses a feature
        // group), the video quality has to be requested through the feature group as well.
        //
        // The validation triggers on setQualitySelector() having been called at all, not on the
        // quality it was given, so this flag -- not the resolved feature below -- is what decides
        // whether that setter may be used. videoQualityAsGroupableFeature() can legitimately fail
        // to map the current quality, and falling back to setQualitySelector() in that case would
        // reintroduce the very exception this works around.
        //
        // Both halves of canApplyVideoStabilization() gate the group. The platform has to be able
        // to verify feature combinations: where it cannot, the resolver would conflate "could not
        // check" with "unsupported", quietly discard the stored video quality and produce
        // untruthful notices. Cameras behind that gate use the pre-1.6 non-groupable setters
        // below instead, which are legal exactly because no feature group is in use then. And the
        // group exists solely to negotiate stabilization against the quality, so a camera that
        // supports no stabilization at all has nothing to negotiate: it takes the plain fallback
        // path directly, which produces the identical output without a needless feature-group
        // round.
        // Slow motion: preview and video only, in a high-speed session, none of the features below
        val slowMotionCapabilities =
            if (isVideoMode && !combined && slowMotion && !slowMotionFailed) {
                highSpeedCapabilities(cameraSelector)
            } else {
                null
            }
        val useSlowMotion = slowMotionCapabilities != null

        val usesFeatureGroup = videoSession && !useSlowMotion && enableEIS &&
                canApplyVideoStabilization()
        // 10-bit HLG recording. Inside a feature group it is requested as a feature below; outside
        // one the plain dynamic range setters apply, which are legal exactly because no group is
        // in use.
        // The Samsung HAL refuses 4K at 60 fps together with 10-bit HDR, so 60 fps wins.
        val useFps60 = videoSession && !useSlowMotion && fps60 && isFps60Supported()
        val useHdr = videoSession && !useSlowMotion && hdrVideo && !useFps60 &&
                isHdrVideoSupported()

        // 60 fps follows the same split: a feature inside a group, the plain target frame rate
        // setter (legal only when no group is in use) outside one. When the Samsung vendor tags
        // are in play they carry the frame rate instead, see below.
        val videoQualityFeature: GroupableFeature? = when {
            usesFeatureGroup -> videoQualityAsGroupableFeature()
            else -> null
        }

        // RAW + JPEG: a DNG beside each photo. Ultra HDR is another output format, so RAW wins.
        val useRawJpeg = rawDng && !videoSession && isRawDngMode && appliedExtension == null &&
                !isPhotonBurst && !mActivity.requiresVideoModeOnly &&
                isRawJpegSupported(cameraSelector)
        dngSource = null

        val captureMode = when {
            // A burst has to follow the shutter, not lock focus per frame or reach into the past
            isPhotonBurst -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
            waitForFocusLock -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
            // The RAW frame is taken with the shot, not picked from the zero shutter lag ring
            useRawJpeg -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
            // CameraX drops ZSL for extensions only after binding, too late for the session.
            enableZsl && appliedExtension == null -> ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
            else -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
        }

        // The photo's orientation, which the analysis stream of viewfinder mode takes over
        val photoRotation = imageCapture?.targetRotation ?: iAnalyzer?.targetRotation ?: rotation
        iAnalyzer = null

        if (isQRMode) {
            val analyzer = QRAnalyzer(mActivity)
            val strategy = ResolutionStrategy(
                Size(960, 960),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
            )
            val mIAnalyzer = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder().setResolutionStrategy(strategy).build()
                )
                .setOutputImageRotationEnabled(true)
                .build()
            qrAnalyzer = analyzer
            mActivity.startFocusTimer()
            iAnalyzer = mIAnalyzer
            mIAnalyzer.setAnalyzer(cameraExecutor, analyzer)
            cameraSelector = CameraSelector.Builder()
                .requireLensFacing(
                    if (isLensFacingSupported(CameraSelector.LENS_FACING_BACK)) {
                        CameraSelector.LENS_FACING_BACK
                    } else {
                        mActivity.showMessage(R.string.qr_rear_camera_unavailable)
                        CameraSelector.LENS_FACING_FRONT
                    }
                )
                .build()
            useCasesList.add(mIAnalyzer)

        } else if (isViewfinderMode) {
            // Preview and analysis only: no ImageCapture or VideoCapture stream competes with the
            // large analysis stream, whose frames become the photo
            imageCapture = null
            val stacker = mActivity.imageCapturer.viewfinderStacker
            // The largest frames of the previewed aspect ratio, so the photo frames what the
            // viewfinder shows at the most detail the stream has. A fixed target size could
            // fall back to a smaller one on a camera that has no size close to it.
            val analysis = ImageAnalysis.Builder()
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(aspectRatioStrategy)
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .build()
                )
                .setTargetRotation(photoRotation)
                .build()
            analysis.setAnalyzer(stacker.executor, stacker)
            iAnalyzer = analysis
            useCasesList.add(analysis)

        } else {
            if (videoSession) {

                mActivity.micOffIcon.visibility = when {
                    !isVideoMode || includeAudio -> View.GONE
                    else -> View.VISIBLE
                }

                val recorderBuilder = Recorder.Builder()

                // camera-video 1.6 writes mp4 through the media3 muxer, which cannot keep up with
                // 2160p on a Tensor device: the audio queue overflows a few seconds in and stop
                // then has to drain everything the muxer is behind by. The platform muxer, which
                // is what every release up to 1.5 used, keeps up. Both live in an internal
                // package, so this has to be re-checked on every camera-video upgrade.
                recorderBuilder.setMuxerFactory { MediaMuxerImpl() }

                if (useHdr) recorderBuilder.useLimitedRangeHlg()

                if (slowMotionCapabilities != null) {
                    // The stored quality is one for regular recording: take the largest
                    // high-speed one instead
                    val qualities = slowMotionCapabilities.getSupportedQualities(DynamicRange.SDR)
                    Log.i(TAG, "Slow motion qualities $qualities")
                    if (qualities.isNotEmpty()) {
                        recorderBuilder.setQualitySelector(QualitySelector.fromOrderedList(qualities))
                    }
                } else if (!usesFeatureGroup) {
                    recorderBuilder.setQualitySelector(QualitySelector.from(videoQuality))
                }

                val videoCaptureBuilder = VideoCapture.Builder(recorderBuilder.build())

                if (useHdr && !usesFeatureGroup) {
                    videoCaptureBuilder.setDynamicRange(DynamicRange.HLG_10_BIT)
                }


                // The Samsung HAL does not offer 4K at 60 through the standard stream
                // configuration map, which is all CameraX consults, so the vendor tags are added
                // on top. If the camera then refuses the session, onCameraStateChanged() turns
                // them off for the rest of the process and rebinds.
                vendorFpsActive = false
                if (useFps60 && samsungTags && !vendorFpsFailed) {
                    val info = try {
                        cameraProvider?.getCameraInfo(cameraSelector)
                    } catch (exception: IllegalArgumentException) {
                        null
                    }
                    if (info != null) {
                        val tagCount = applySamsungFps60(info, videoCaptureBuilder)
                        vendorFpsActive = tagCount > 0
                        reportFps60(tagCount, useHdr = hdrVideo)
                    }
                }

                if (useFps60 && !usesFeatureGroup && !vendorFpsActive) {
                    videoCaptureBuilder.setTargetFrameRate(Range(60, 60))
                }

                // On cameras where the feature group is not used (see canApplyVideoStabilization)
                // EIS is deliberately left off. The pre-1.6 stabilization setters cannot be applied
                // on top of the recorder's higher qualities -- UHD in particular is in none of the
                // stabilization-guaranteed configurations -- so requesting them would either kill
                // the preview or force the quality down. We keep the selected quality (4K by
                // default) and simply do not stabilize. This is the app's long-standing behavior
                // (EIS regressed here when it moved off the Camera2 API); the toggle is hidden
                // rather than left inert on these cameras, and implementing EIS for them -- the
                // pre-1.6 setters, restricted to the qualities that permit them -- is a separate
                // change that needs a device the feature group cannot serve to test on.

                // A high-speed session takes no mirror mode
                if (mActivity.camConfig.saveVideoAsPreviewed && !useSlowMotion) {
                    videoCaptureBuilder.setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                }

                videoCapture = videoCaptureBuilder.build()

                useCasesList.add(videoCapture!!)
            }

            if (useSlowMotion) {
                // A high-speed session has no still stream
                imageCapture = null
            } else if (!mActivity.requiresVideoModeOnly) {
                imageCapture = builder.let {
                    it.setCaptureMode(captureMode)


                    it.setTargetRotation(
                        imageCapture?.targetRotation
                            ?: rotation
                    )

                    val resolutionSelectorBuilder = ResolutionSelector.Builder()
                        .setAspectRatioStrategy(aspectRatioStrategy)

                    // A maximum resolution JPEG would not combine with the RAW stream
                    if (selectHighestResolution && !isPhotonBurst && !useRawJpeg) {
                        resolutionSelectorBuilder.setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                    }

                    it.setResolutionSelector(resolutionSelectorBuilder.build())

                    // The screen flash needs its overlay before the mode may be set
                    val screenFlash = mActivity.previewView.screenFlash
                    val frontScreenFlash = lensFacing == CameraSelector.LENS_FACING_FRONT &&
                            screenFlash != null && !isVideoMode
                    if (frontScreenFlash) it.setScreenFlash(screenFlash!!)
                    val storedFlash = flashMode
                    it.setFlashMode(
                        if (storedFlash == ImageCapture.FLASH_MODE_SCREEN && !frontScreenFlash) {
                            ImageCapture.FLASH_MODE_OFF
                        } else {
                            storedFlash
                        }
                    )

                    it.setJpegQuality(photoQuality)

                    if (isPhotonBurst) {
                        it.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW)
                        it.setFlashMode(ImageCapture.FLASH_MODE_OFF)
                        Camera2Interop.Extender(it)
                            .setSessionCaptureCallback(NightCapturer.lastResult)
                    } else if (useRawJpeg) {
                        it.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
                        rawResults.clear()
                        Camera2Interop.Extender(it).setSessionCaptureCallback(rawResults)
                    } else if (!videoSession && ultraHdr && isUltraHdrSupported()) {
                        it.setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)
                    }

                    // A vendor extension runs its own pipeline
                    if (!videoSession && !isPhotonBurst && appliedExtension == null &&
                        samsungTags && !samsungPhotoTagsFailed
                    ) {
                        val info = try {
                            cameraProvider?.getCameraInfo(cameraSelector)
                        } catch (exception: IllegalArgumentException) {
                            null
                        }
                        if (info != null) {
                            val tags = applySamsungPhotoTags(info, it)
                            samsungPhotoTagsActive = tags.isNotEmpty()
                            reportSamsungPhotoTags(tags)
                        }
                    }

                    it.build()
                }

                useCasesList.add(imageCapture!!)
            }
        }

        val previewBuilder = Preview.Builder()
            .also {
                if (useHdr && !usesFeatureGroup) it.setDynamicRange(DynamicRange.HLG_10_BIT)
            }
            .setTargetRotation(
                preview?.targetRotation
                    ?: rotation
            )
        // A high-speed session gives the preview the video's size and takes no selector
        if (!useSlowMotion) {
            previewBuilder.setResolutionSelector(
                ResolutionSelector.Builder().setAspectRatioStrategy(aspectRatioStrategy).build()
            )
        }

        // Pixels and potentially other devices enable EIS by default, which reduces the field of
        // view and image quality for image capture if it's not explicitly disabled.
        //
        // setPreviewStabilizationEnabled() is one of the non-groupable setters that SessionConfig
        // rejects outright once a feature group is in use, so it must not be called at all --
        // with either value -- when stabilization is being requested through the feature group
        // below. On every other path it is explicitly disabled: EIS is not applied off the feature
        // group (see the VideoCapture builder above), and leaving it unset would let a device
        // default preview stabilization cost photo capture its field of view.
        when {
            usesFeatureGroup || useSlowMotion -> {}

            else -> previewBuilder.setPreviewStabilizationEnabled(false)
        }

        preview = previewBuilder.build().also {
            useCasesList.add(it)
            it.surfaceProvider = mActivity.previewView.surfaceProvider
        }

        mActivity.forceUpdateOrientationSensor()

        // The list ordering encodes priority (highest priority first): CameraX walks the subsets
        // of this list in order and binds the first one the camera supports, so trailing features
        // are the ones given up first.
        //
        // The video quality leads because it is an explicit, deliberate choice from a spinner,
        // whereas stabilization is a toggle that defaults to on and that most users never touch;
        // an explicit choice should not lose to a default. This inverts the CameraX 1.5.x
        // behaviour, where asking for 2160p on a Pixel silently recorded at 1080p because
        // stabilization won. Whatever is given up is now reported by onFeaturesSelected().
        //
        // Both stabilization features are listed because the EIS toggle is offered whenever
        // either kind is supported (see canApplyVideoStabilization). They share one feature
        // type, so CameraX never selects both and skips the subsets containing the pair; the
        // effective order is quality+preview-stabilization, quality+video-stabilization, quality
        // alone, then the same three without the quality. Preview stabilization is preferred
        // because it stabilizes the preview and the recording alike, making the framing that is
        // shown the framing that is recorded, while video stabilization only stabilizes the file.
        //
        // If the quality feature is dropped the quality follows Recorder's default quality
        // selector (FHD, HD, SD in that order).
        val preferredFeatures = arrayListOf<GroupableFeature>()

        if (usesFeatureGroup) {
            videoQualityFeature?.let { preferredFeatures.add(it) }
            if (useFps60 && !vendorFpsActive) preferredFeatures.add(GroupableFeature.FPS_60)
            if (useHdr) preferredFeatures.add(GroupableFeature.HDR_HLG10)
            preferredFeatures.add(GroupableFeature.PREVIEW_STABILIZATION)
            preferredFeatures.add(GroupableFeatures.VIDEO_STABILIZATION)
        }

        // Not every camera can run video, photo and preview at once. Ask before binding rather
        // than binding and retrying without the photo use case when it throws: an
        // IllegalArgumentException from bindToLifecycle() carries no indication of which
        // constraint was violated, so the retry could not tell "this camera can't do video plus
        // photo" apart from any other misconfiguration, and would answer both by silently
        // dropping in-video snapshots. A genuine bug then looked like a missing feature. This
        // asks the specific question, and leaves unexpected exceptions to surface as failures.
        //
        // Asking costs 80-140 ms, because the camera service resolves the whole feature group to
        // answer it, so the verdict is cached (snapshotDropReason) and every entry into video mode
        // after the first is free.
        val snapshotUseCase = imageCapture
        if (videoSession && snapshotUseCase != null) {
            val probeKey = SnapshotProbeKey(
                lensFacing, videoQuality, usesFeatureGroup, captureMode, selectHighestResolution,
                useHdr, useFps60 && !vendorFpsActive
            )

            if (!snapshotDropReason.containsKey(probeKey)) {
                snapshotProbeCount++

                val cameraInfo = try {
                    cameraProvider?.getCameraInfo(cameraSelector)
                } catch (exception: IllegalArgumentException) {
                    Log.e(TAG, "Failed to query camera info", exception)
                    mActivity.showMessage(mActivity.getString(R.string.bind_failure))
                    return
                }

                fun isSupported(useCases: List<UseCase>, features: Set<GroupableFeature>) =
                    cameraInfo?.isSessionConfigSupported(
                        SessionConfig(useCases = useCases, requiredFeatureGroup = features)
                    ) == true

                // When a quality feature is about to be requested, the probe has to require that
                // quality too: a camera can be able to run the three plain streams yet not at the
                // chosen quality, and a probe without it would keep the snapshot use case and leave
                // the conflict to the feature-group resolver -- which resolves it by dropping the
                // *quality*, with a notice blaming the camera for a quality it does support. The
                // quality wins the conflict because it is an explicit choice from the settings while
                // in-video snapshots are an implicit capability (the same reasoning as the preferred
                // feature ordering above), and giving up the snapshots is already the established
                // answer when they can't be bound at all. The second isSupported(useCasesList,
                // emptySet()) arm keeps the snapshots when the quality is unreachable even without
                // them: dropping them would buy nothing, and the resolver's "unsupported quality"
                // notice is genuinely true then.
                val requiredFeatures = listOfNotNull(
                    videoQualityFeature,
                    GroupableFeature.FPS_60.takeIf { usesFeatureGroup && useFps60 && !vendorFpsActive },
                    GroupableFeature.HDR_HLG10.takeIf { usesFeatureGroup && useHdr },
                ).toSet()

                snapshotDropReason[probeKey] = when {
                    requiredFeatures.isEmpty() -> when {
                        isSupported(useCasesList, emptySet()) -> null
                        else -> "Video, photo and preview can't be bound together on this camera"
                    }

                    isSupported(useCasesList, requiredFeatures) -> null
                    isSupported(useCasesList - snapshotUseCase, requiredFeatures) -> {
                        "This camera can't record at the selected video quality with in-video " +
                                "snapshots enabled"
                    }

                    isSupported(useCasesList, emptySet()) -> null
                    else -> "Video, photo and preview can't be bound together on this camera"
                }
            }

            val dropReason = snapshotDropReason[probeKey]
            if (dropReason != null && combined) {
                // Photo and video can't share this session: each mode binds its own
                Log.i(TAG, "$dropReason; switching modes by rebinding")
                startCamera(true, allowCombined = false)
                return
            }
            if (dropReason != null) {
                Log.i(TAG, "$dropReason; disabling snapshots while recording")
                useCasesList.remove(snapshotUseCase)
                imageCapture = null
            }
        }

        try {
            val sessionConfig = if (useSlowMotion) {
                slowMotionSession(videoCapture!!, preview!!)
            } else {
                SessionConfig(
                    useCases = useCasesList,
                    preferredFeatureGroup = preferredFeatures
                )
            }

            if (preferredFeatures.isNotEmpty()) {
                val requested = preferredFeatures.toList()
                val boundLensFacing = lensFacing
                sessionConfig.setFeatureSelectionListener(
                    ContextCompat.getMainExecutor(mActivity)
                ) { selected ->
                    onFeaturesSelected(boundLensFacing, requested, videoQualityFeature, selected)
                }
            }

            camera = cameraProvider!!.bindToLifecycle(
                mActivity, cameraSelector,
                sessionConfig
            )
            boundSessionConfig = sessionConfig
            combinedSession = combined
            if (combined) Log.i(TAG, "Photo and video bound together")
            if (useRawJpeg) dngSource = camera?.let { dngSourceOf(it) }
            whiteBalanceLock = false
            captureLock = false
            applyColorSettings()
            applyLowLightBoost()
            if (isViewfinderMode) {
                // What the camera offers against what CameraX chose for the analysis stream
                val largestYuv = camera?.let { Camera2CameraInfo.from(it.cameraInfo) }
                    ?.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.YUV_420_888)
                    ?.sortedByDescending { it.width.toLong() * it.height }
                    ?.take(3)
                Log.i(
                    TAG, "Viewfinder mode: analysis ${iAnalyzer?.resolutionInfo?.resolution}, " +
                            "preview ${preview?.resolutionInfo?.resolution}, " +
                            "largest YUV ${largestYuv?.joinToString()}"
                )
            }
        } catch (exception: RuntimeException) {
            // A vendor extension can still fail to initialize at bind time even though the
            // pre-flight probe in isExtensionUsable() passed. When one was applied, record the
            // failure so the mode stops being offered, rather than letting the exception kill the
            // process or -- equally bad -- retrying the same doomed bind on every resume.
            val key = appliedExtension
            if (key == null) {
                // No extension in play: an IllegalArgumentException is a plain unsupported
                // configuration (reported and swallowed); anything else is a real bug that must
                // stay visible.
                if (exception is IllegalArgumentException && useSlowMotion) {
                    Log.e(TAG, "Slow motion failed to bind", exception)
                    slowMotionFailed = true
                    mActivity.showMessage(mActivity.getString(R.string.slow_motion_unavailable))
                    startCamera(true)
                    return
                }
                if (exception is IllegalArgumentException && combined) {
                    Log.e(TAG, "Photo and video failed to bind together", exception)
                    startCamera(true, allowCombined = false)
                    return
                }
                if (exception is IllegalArgumentException) {
                    Log.e(TAG, "Failed to bind use cases", exception)
                    mActivity.showMessage(mActivity.getString(R.string.bind_failure))
                    return
                }
                throw exception
            }

            // With an extension applied, only the vendor's known-permanent signatures mean "this
            // mode is unusable here": UnsupportedOperationException (a vendor extender that
            // advertised the mode and then threw from its own init -- Pixels: "Framework size list
            // map not supported in pixel path") and IllegalArgumentException (an extension bind
            // always uses the same fixed pair of use cases, so an invalid configuration is as
            // permanent as any other vendor failure). Anything else is a real bug and is rethrown
            // rather than hidden behind a silent mode switch.
            if (exception !is UnsupportedOperationException && exception !is IllegalArgumentException) {
                throw exception
            }

            Log.e(TAG, "Extension mode $extMode failed to bind; disabling it", exception)
            extensionUsability[key] = false
            mActivity.showMessage(mActivity.getString(R.string.extension_mode_unavailable))

            // The bind never completed: currentMode still names the mode that was just disabled
            // and nothing is rendering into the preview. Refreshing the tabs alone would only
            // *visually* select another tab, leaving a frozen preview behind a lying tab bar.
            // Switch for real -- switchMode() rebinds, moves the highlight and refreshes the tabs.
            // Recursion stops because the default mode uses no extension.
            switchMode(DEFAULT_CAMERA_MODE)
            return
        }

        loadTabs()

        // Every bind hands out a fresh LiveData in extension modes, and the old observer would
        // otherwise stay attached: after a handful of mode switches a single zoom step redrew the
        // thumb once per bind that had ever happened.
        zoomStateSource?.removeObserver(zoomStateObserver)
        zoomStateSource = null
        zoomState = null
        // Reading the new one is what costs ~100 ms behind an extension, and nothing before the
        // next message needs it: the bar below draws a freshly bound camera's 1.0x either way, and
        // every other reader is a gesture.
        handler.removeCallbacks(attachZoomState)
        handler.post(attachZoomState)

        boundCameraOpened = false
        cameraStateSource = camera?.cameraInfo?.cameraState?.also {
            it.observe(mActivity, cameraStateObserver)
        }

        mActivity.zoomBar.updateThumb(false)

        camera?.cameraInfo?.exposureState?.let { mActivity.exposureBar.setExposureConfig(it) }

        mActivity.settingsDialog.torchToggle.isChecked = false

        // Focus camera on touch/tap
        mActivity.previewView.setOnTouchListener(mActivity)
        camera?.cameraInfo?.let { mActivity.previewView.applyPreviewRatio(aspectRatio, it) }

        if (isInPhotoMode) {
            mActivity.sensorNotifier?.forceUpdateGyro()
        } else {
            mActivity.gCircleFrame.visibility = View.GONE
        }
    }

    // Night and PhotoFoto on a Camera2 session of Vcam's own. False when this camera can't have
    // one; the caller binds CameraX instead.
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun startBurstSession(): Boolean {
        if (!persistentSession || burstSessionFailed) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val session = try {
            val info = cameraProvider?.getCameraInfo(cameraSelector) ?: return false
            val cameraId = Camera2CameraInfo.from(info).cameraId
            val manager = mActivity.getSystemService(CameraManager::class.java)
            val characteristics = manager.getCameraCharacteristics(cameraId)
            val rawSize = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.RAW_SENSOR)
                ?.maxByOrNull { it.width.toLong() * it.height }
                ?: return false
            BurstSession(
                manager, cameraId, characteristics, rawSize, whiteBalance,
                onStreaming = { onBurstSessionStreaming(it) },
                onError = { failed, cause -> onBurstSessionError(failed, cause) },
            )
        } catch (e: Exception) {
            Log.e(TAG, "No camera session of our own for this camera", e)
            return false
        }

        // CameraX was unbound above
        camera = null
        imageCapture = null
        preview = null
        boundSessionConfig = null
        dngSource = null
        whiteBalanceLock = false
        captureLock = false
        burstSession = session
        session.start()
        mActivity.showSessionView(session.viewfinderSize) { session.attachViewfinder(it) }
        Log.i(
            TAG, "$currentMode on a camera session: camera ${session.cameraId}, " +
                    "raw ${session.rawSize}, viewfinder ${session.viewfinderSize}"
        )

        loadTabs()

        zoomStateSource?.removeObserver(zoomStateObserver)
        zoomStateSource = null
        handler.removeCallbacks(attachZoomState)
        zoomState = session.zoomState
        mActivity.zoomBar.updateThumb(false)
        mActivity.exposureBar.setExposureConfig(session.exposureState)
        mActivity.settingsDialog.torchToggle.isChecked = false

        // Taps and pinches still land on the PreviewView under the session's viewfinder
        mActivity.previewView.setOnTouchListener(mActivity)
        mActivity.previewView.applyPreviewRatio(
            AspectRatio.RATIO_4_3,
            session.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
        )

        // photoRotation
        mActivity.forceUpdateOrientationSensor()
        if (isInPhotoMode) mActivity.sensorNotifier?.forceUpdateGyro()
        return true
    }

    private fun closeBurstSession() {
        val session = burstSession ?: return
        burstSession = null
        zoomState = null
        session.close()
        mActivity.showPreviewTransition()
        mActivity.hideSessionView()
    }

    private fun onBurstSessionStreaming(session: BurstSession) {
        if (burstSession !== session) return
        mActivity.onPreviewStreaming()
    }

    // Lost to another app, or the camera refused the session: CameraX takes over, and knows how to
    // wait for a camera to come back
    private fun onBurstSessionError(session: BurstSession, cause: Exception) {
        if (burstSession !== session) return
        Log.e(TAG, "The camera session failed, binding CameraX instead", cause)
        burstSessionFailed = true
        closeBurstSession()
        if (mActivity.isStarted) startCamera(true)
    }

    fun setZoomRatio(ratio: Float) {
        val session = burstSession
        if (session == null) {
            camera?.cameraControl?.setZoomRatio(ratio)
            return
        }
        session.setZoomRatio(ratio)
        zoomState = session.zoomState
        mActivity.zoomBar.updateThumb()
    }

    fun setLinearZoom(linearZoom: Float) {
        val session = burstSession
        if (session == null) {
            camera?.cameraControl?.setLinearZoom(linearZoom)
            return
        }
        session.setLinearZoom(linearZoom)
        zoomState = session.zoomState
        mActivity.zoomBar.updateThumb()
    }

    fun setExposureIndex(index: Int) {
        val session = burstSession
        if (session == null) {
            camera?.cameraControl?.setExposureCompensationIndex(index)
        } else {
            session.setExposureIndex(index)
        }
    }

    fun snapPreview() {
        // The moving still of a burst shot is the feedback; a flash would take it down
        if (mActivity.isBurstAnimating) return

        if (selfIlluminate) {

            val animation: Animation = AlphaAnimation(0f, 0.8f)
            animation.duration = PREVIEW_SL_OVERLAY_DUR
            animation.interpolator = LinearInterpolator()
            animation.fillAfter = true

            mActivity.mainOverlay.setImageResource(android.R.color.white)

            animation.setAnimationListener(
                object : Animation.AnimationListener {
                    override fun onAnimationStart(p0: Animation?) {
                        mActivity.mainOverlay.visibility = View.VISIBLE
                    }

                    override fun onAnimationEnd(p0: Animation?) {}

                    override fun onAnimationRepeat(p0: Animation?) {}

                }
            )

            mActivity.mainOverlay.startAnimation(animation)

        } else {

            val animation: Animation = AlphaAnimation(1f, 0f)
            animation.duration = PREVIEW_SNAP_DURATION
            animation.interpolator = LinearInterpolator()
            animation.repeatMode = Animation.REVERSE

            mActivity.mainOverlay.setImageResource(android.R.color.black)

            animation.setAnimationListener(
                object : Animation.AnimationListener {
                    override fun onAnimationStart(p0: Animation?) {
                        mActivity.mainOverlay.visibility = View.VISIBLE
                    }

                    override fun onAnimationEnd(p0: Animation?) {
                        mActivity.mainOverlay.visibility = View.INVISIBLE
                        mActivity.mainOverlay.setImageResource(android.R.color.transparent)
                    }

                    override fun onAnimationRepeat(p0: Animation?) {}

                }
            )

            mActivity.mainOverlay.startAnimation(animation)
        }
    }

    // PhotoFoto, and night mode without a vendor night extension: a RAW burst merged by the
    // PhotonCamera engine (arm64 only). Only in the plain camera activity: lock
    // screen sessions must not write the engine's preferences, and capture intents expect one
    // quick shot.
    private fun isBurstSupported(lensFacing: Int): Boolean {
        if (!isPhotonUsable) return false
        if (mActivity.javaClass != MainActivity::class.java) return false

        val cameraInfo = try {
            cameraProvider?.getCameraInfo(
                CameraSelector.Builder().requireLensFacing(lensFacing).build()
            )
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Unable to resolve camera info for the night mode check", exception)
            null
        } ?: return false

        return ImageCapture.OUTPUT_FORMAT_RAW in
                ImageCapture.getImageCaptureCapabilities(cameraInfo).supportedOutputFormats
    }

    // Whether the bound camera takes its photos as a burst merged by PhotonCamera
    var isPhotonBurst = false
        private set

    // probeOnMiss is false because tab refreshes must never pay for a vendor probe on the main
    // thread (see loadTabs); an unprobed mode is left out of the tabs for now, exactly like a
    // transiently-failed probe always was, and comes back on the refresh that follows its probe.
    private fun availableModes(): Set<CameraMode> {
        return CameraMode.entries.filter {
            when (it) {
                CameraMode.CAMERA, CameraMode.VIDEO -> true
                CameraMode.VIEWFINDER -> ViewfinderStacker.isAvailable
                CameraMode.QR_SCAN -> mActivity !is SecureMainActivity
                CameraMode.PHOTOFOTO -> isBurstSupported(CameraSelector.LENS_FACING_BACK) ||
                        isBurstSupported(CameraSelector.LENS_FACING_FRONT)
                else -> {
                    check(it.extensionMode != ExtensionMode.NONE)
                    (it == CameraMode.NIGHT && (
                            isBurstSupported(CameraSelector.LENS_FACING_BACK) ||
                                    isBurstSupported(CameraSelector.LENS_FACING_FRONT)
                            )) || isExtensionUsable(
                        FRONT_CAMERA_SELECTOR, CameraSelector.LENS_FACING_FRONT,
                        it.extensionMode, probeOnMiss = false
                    ) || isExtensionUsable(
                        REAR_CAMERA_SELECTOR, CameraSelector.LENS_FACING_BACK,
                        it.extensionMode, probeOnMiss = false
                    )
                }
            }
        }.toSet()
    }

    // The (selector, cache key) pairs availableModes() needs a verdict for that only a vendor
    // probe can answer. Deliberately a pure cache check: even asking whether a mode is
    // advertised costs a vendor proxy round trip (see probeExtension), so the probe round has
    // to answer that too.
    private fun unprobedExtensions(): List<Pair<CameraSelector, Pair<Int, Int>>> {
        if (extensionsManager == null || cameraProvider == null) return emptyList()

        val result = arrayListOf<Pair<CameraSelector, Pair<Int, Int>>>()
        for (mode in CameraMode.entries) {
            if (mode.extensionMode == ExtensionMode.NONE) continue
            for ((selector, lensFacing) in arrayOf(
                FRONT_CAMERA_SELECTOR to CameraSelector.LENS_FACING_FRONT,
                REAR_CAMERA_SELECTOR to CameraSelector.LENS_FACING_BACK,
            )) {
                val key = lensFacing to mode.extensionMode
                if (extensionUsability[key] == null) {
                    result.add(selector to key)
                }
            }
        }
        return result
    }

    private var extensionProbesInFlight = false

    private fun loadTabs() {
        if (!mActivity.shouldShowCameraModeTabs()) {
            return
        }

        // Refreshing the tabs must not run extension probes on the calling (main) thread: the
        // first refresh after process start needs one vendor-extender init round trip over
        // binder per advertised mode per lens, which measures at over half a second of blocked
        // main thread -- more than a hundred dropped frames -- during startup on a Pixel 7 Pro.
        // The probes run on their own short-lived thread instead (not cameraExecutor, which the
        // QR analyzer may be draining) and the tabs are built once every verdict is in, so the
        // tab bar still appears exactly once, fully formed, at the same time it used to; until
        // then swipes and taps resolve to no tab and the app simply stays in the current mode.
        // Later refreshes find the cache warm and rebuild synchronously, exactly as before.
        val pending = unprobedExtensions()
        if (pending.isEmpty()) {
            buildTabs()
            return
        }

        if (extensionProbesInFlight) return
        val provider = cameraProvider ?: return
        val em = extensionsManager ?: return
        extensionProbesInFlight = true

        thread {
            val verdicts = HashMap<Pair<Int, Int>, Boolean?>()
            for ((selector, key) in pending) {
                verdicts[key] = probeExtension(provider, em, selector, key.second)
            }

            ContextCompat.getMainExecutor(mActivity).execute {
                extensionProbesInFlight = false
                if (mActivity.isDestroyed || mActivity.isFinishing) return@execute

                if (probedCameraProvider !== provider) {
                    // The camera stack was reinitialized while probing: these verdicts describe
                    // vendor state that no longer exists (the same reasoning as the cache clear
                    // in initializeCamera). Any refresh that ran for the new provider found this
                    // round still in flight and skipped scheduling, so start over for it.
                    loadTabs()
                    return@execute
                }

                for ((key, verdict) in verdicts) {
                    // Only fill in keys that are still unprobed. A bind failure that ran while this
                    // round was in flight may have blacklisted the mode (extensionUsability[key] =
                    // false); that verdict is fresher than this probe's and must not be overwritten
                    // -- otherwise a mode that just failed to bind would be offered again.
                    if (verdict != null && extensionUsability[key] == null) {
                        extensionUsability[key] = verdict
                    }
                }
                buildTabs()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildTabs() {
        val tabLayout = mActivity.tabLayout
        val availableModes = availableModes()

        if (availableModes == tabLayout.getAllModes()) {
            return
        }

        Log.i(TAG, "Refreshing tabs...")

        tabLayout.removeAllTabs()

        availableModes.forEach { mode ->
            tabLayout.newTab().let { tab ->
                tab.setText(mode.uiName)

                tab.view.setOnTouchListener { _, e ->
                    if (e.action == MotionEvent.ACTION_UP) {
                        mActivity.finalizeMode(tab)
                    }
                    false
                }
                // A tap has committed its tab on the finger's lift, and still holds it pressed
                // when it clicks it. A click from an accessibility service or a key has no touch
                // to do that, and on its own would only select the tab.
                tab.view.setOnClickListener {
                    if (!it.isPressed) {
                        mActivity.finalizeMode(tab)
                    }
                }
                tab.tag = mode

                // Highlight the mode the camera is really in, not the default one: the tabs are
                // also rebuilt long after startup, once the extension probes report back.
                tabLayout.addTab(tab, mode == currentMode)
            }
        }
    }

    fun switchMode(mode: CameraMode) {
        if (currentMode == mode) {
            return
        }

        val inSession = canSwitchInSession(mode)

        currentMode = mode

        mActivity.cancelFocusTimer()

        isQRMode = mode == CameraMode.QR_SCAN

        isVideoMode = mode == CameraMode.VIDEO

        if (isQRMode) {
            mActivity.qrOverlay.visibility = View.VISIBLE
            mActivity.thirdOption.visibility = View.INVISIBLE

            if (scanAllCodes) {
                mActivity.setFlipCameraIcon(
                    R.drawable.cancel, R.string.stop_scanning_all_formats
                )
                mActivity.qrScanToggles.visibility = View.GONE
            } else {
                mActivity.setFlipCameraIcon(
                    R.drawable.auto, R.string.scan_all_formats
                )
                mActivity.qrScanToggles.visibility = View.VISIBLE
            }

            mActivity.cancelButtonView.visibility = View.INVISIBLE

            mActivity.captureButton.setBackgroundResource(android.R.color.transparent)
            // Entering QR mode always leaves the torch off
            mActivity.setCaptureButtonIcon(R.drawable.torch_off_button, R.string.turn_torch_on)

            mActivity.micOffIcon.visibility = View.GONE
        } else {
            mActivity.qrOverlay.visibility = View.INVISIBLE
            mActivity.thirdOption.visibility = View.VISIBLE
            mActivity.setFlipCameraIcon(R.drawable.flip_camera, R.string.flip_camera)
            mActivity.cancelButtonView.visibility = View.VISIBLE

            mActivity.qrScanToggles.visibility = View.GONE

            mActivity.captureButton.setBackgroundResource(R.drawable.cbutton_bg)

            if (isVideoMode) {
                mActivity.setCaptureButtonIcon(R.drawable.recording, R.string.start_recording)
            } else {
                mActivity.setCaptureButtonIcon(R.drawable.camera_shutter, R.string.capture)
                mActivity.micOffIcon.visibility = View.GONE
            }
        }

        mActivity.updateSelfTimerBadge()

        if (inSession) {
            switchModeInSession()
        } else {
            startCamera(true)
        }

        // A mode can change with no touch involved, so the strip follows the camera and not the
        // other way round - currentMode, because an extension that fails to bind falls back to
        // another mode from inside startCamera(). Left until after that rebind, which blocks the
        // main thread for long enough to swallow the animation whole.
        if (mActivity.shouldShowCameraModeTabs()) {
            mActivity.tabLayout.getTabForMode(currentMode)?.let { tab ->
                mActivity.tabLayout.goToTab(tab)
            }
        }
    }

    // Photo and video are both bound (combinedSession): the mode changes around the running
    // session. What startCamera() and the first frame of a new stream would set per mode is set
    // here instead.
    private fun switchModeInSession() {
        mActivity.imageCapturer.cancelPendingCaptureRequest()
        mActivity.exposureBar.hidePanel()
        modePref = mActivity.getSharedPreferences(currentMode.name, Context.MODE_PRIVATE)

        mActivity.micOffIcon.visibility =
            if (isVideoMode && !includeAudio) View.VISIBLE else View.GONE

        whiteBalanceLock = false
        captureLock = false
        applyColorSettings()
        // Normally run once the new stream starts, which does not happen here
        reloadSettings()

        mActivity.forceUpdateOrientationSensor()
        if (isInPhotoMode) {
            mActivity.sensorNotifier?.forceUpdateGyro()
        } else {
            mActivity.gCircleFrame.visibility = View.GONE
        }
        Log.i(TAG, "Switched to $currentMode without rebinding")
    }

    fun showMoreOptionsForQR() {
        val builder = MaterialAlertDialogBuilder(mActivity)
        builder.setTitle(mActivity.resources.getString(R.string.more_options))

        val optionNames = arrayListOf<String>()
        val optionValues = arrayListOf<Boolean>()

        for (format in BarcodeFormat.entries) {

            if (format in commonFormats) continue

            optionNames.add(format.name)

            val formatSRep = "${SettingValues.Key.SCAN}_$format"
            optionValues.add(
                commonPref.getBoolean(
                    formatSRep,
                    false
                )
            )
        }

        builder.setMultiChoiceItems(
            optionNames.toArray(arrayOf<String>()),
            optionValues.toBooleanArray()
        ) { _, index, isChecked ->
            optionValues[index] = isChecked
        }

        // Add OK and Cancel buttons
        builder.setPositiveButton(getString(R.string.ok)) { _, _ ->

            val allCommonFormatsDisabled = commonFormats.none {
                allowedFormats.contains(it)
            }

            // If all formats displayed outside the dialog are disabled (main QR scanner
            // UI)
            if (allCommonFormatsDisabled) {
                val noOptionWasChecked = optionValues.none { it }

                // If no option is selected within the check box too (implying no barcode format
                // is selected at all) - don't make apply the selction made by the user
                if (noOptionWasChecked) {
                    mActivity.showMessage(
                        getString(R.string.no_barcode_selected)
                    )
                    return@setPositiveButton
                }
            }

            commonPref.edit {
                for ((index, element) in optionNames.withIndex()) {

                    val optionName = element
                    val optionValue = optionValues[index]

                    val formatSRep = "${SettingValues.Key.SCAN}_$optionName"

                    val format = BarcodeFormat.valueOf(optionName)

                    if (optionValue) {
                        if (format !in allowedFormats)
                            allowedFormats.add(format)
                    } else {
                        allowedFormats.remove(format)
                    }

                    putBoolean(formatSRep, optionValue)
                }
            }

            qrAnalyzer?.refreshHints()
        }

        builder.setNegativeButton(R.string.cancel, null)

        // Create and show the alert dialog
        val dialog = builder.create()

        dialog.setOnShowListener {
            val button: Button = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            button.setOnClickListener {

            }
        }

        dialog.showIgnoringShortEdgeMode()
    }

    fun onStorageLocationNotFound() {
        // Reverting back to DEFAULT_MEDIA_STORE_CAPTURE_PATH
        storageLocation = SettingValues.Default.STORAGE_LOCATION

        val builder = MaterialAlertDialogBuilder(mActivity)
            .setTitle(R.string.folder_not_found)
            .setMessage(R.string.reverting_to_default_folder)
            .setPositiveButton(R.string.ok, null)
            .setNeutralButton(R.string.more_settings) { _, _ ->
                MoreSettings.start(mActivity)
            }
        val alertDialog = builder.create()
        alertDialog.setCancelable(false)
        alertDialog.showIgnoringShortEdgeMode()
    }
}
