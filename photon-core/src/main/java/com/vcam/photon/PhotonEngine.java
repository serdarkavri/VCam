package com.vcam.photon;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.TotalCaptureResult;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.SizeF;

import androidx.annotation.MainThread;
import androidx.annotation.WorkerThread;

import com.particlesdevs.photoncamera.api.CameraMode;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CaptureController;
import com.particlesdevs.photoncamera.capture.ZoomController;
import com.particlesdevs.photoncamera.processing.ImageFrame;
import com.particlesdevs.photoncamera.processing.ImageSaver;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.processing.ProcessingEventsListener;
import com.particlesdevs.photoncamera.processing.encoder.ImageFormatConfig;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.processing.parameters.ExposureIndex;
import com.particlesdevs.photoncamera.processing.parameters.FrameNumberSelector;
import com.particlesdevs.photoncamera.processing.parameters.IsoExpoSelector;
import com.particlesdevs.photoncamera.processing.processor.HdrxProcessor;
import com.particlesdevs.photoncamera.processing.processor.ProcessorBase;
import com.particlesdevs.photoncamera.util.Allocator;

import com.vcam.render.RustRenderer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

/**
 * The only entry point from Vcam into the PhotonCamera engine. Photon keeps its state in
 * statics, so everything it needs is set here before each call.
 */
public final class PhotonEngine {
    private static final String TAG = "PhotonEngine";

    /**
     * One RAW_SENSOR frame, already copied into the engine's native memory so the camera's
     * image can be closed right away. Pass it to {@link #process} or {@link #release} it.
     */
    public static final class Frame {
        final ImageFrame image;
        private long exposureTimeNs;
        private int iso;

        private Frame(ImageFrame image) {
            this.image = image;
        }

        public long timestampNs() {
            return image.timestamp;
        }

        /** The exposure the sensor reports for this frame. Required before processing. */
        public void setExposure(long exposureTimeNs, int iso) {
            this.exposureTimeNs = exposureTimeNs;
            this.iso = iso;
        }

        public void release() {
            if (image.buffer != null) image.close();
        }
    }

    /** Which of PhotonCamera's capture modes a burst follows. */
    public enum Style {
        /** Long handheld shutter, every frame there is. */
        NIGHT,
        /** A short handheld shutter, longer only in the dark, and fewer frames in good light. */
        PHOTO,
    }

    /** The manual exposure for every frame of a burst, and how many frames to shoot. */
    public static final class Plan {
        public final long timeNs;
        public final int iso;
        public final int frames;
        // Of the brighter frames of a bracketed burst; the same as above otherwise
        public final long brightTimeNs;
        public final int brightIso;

        private Plan(long timeNs, int iso, int frames) {
            this(timeNs, iso, frames, timeNs, iso);
        }

        private Plan(long timeNs, int iso, int frames, long brightTimeNs, int brightIso) {
            this.timeNs = timeNs;
            this.iso = iso;
            this.frames = frames;
            this.brightTimeNs = brightTimeNs;
            this.brightIso = brightIso;
        }

        /** IsoExpoSelector.GenerateExpoPair: with bracketing, steps 0, 3, 6... are the bright ones. */
        public boolean isBright(int step) {
            return step % IsoExpoSelector.patternSize == 0;
        }
    }

    /** A RAW burst from one camera, with the metadata of one of its frames. */
    public static final class Burst {
        final String cameraId;
        final CameraCharacteristics characteristics;
        final TotalCaptureResult result;
        final int rotationDegrees;
        final Style style;
        final List<Frame> frames;
        // In place of the result's own request: HDRX takes a white balance from its gains
        final CaptureRequest request;
        // Rendered with VcamPlus's colours
        final boolean vcamPlus;
        // The viewfinder at the shutter press: a VcamPlus photo takes on its colour. May be null.
        final Bitmap viewfinder;
        // Sam Engine: the camera side's tone curve, after the viewfinder's colour
        final boolean samTone;
        // A frame the camera developed itself just before the burst: VcamPlus takes the colour
        // matrix from it, which RAW-only results lack. May be null.
        final CaptureResult developed;
        // Dial down Photon's own HDR / local-contrast / shadow-lifting tunables
        final boolean lowHdr;
        // Bypass Photon's PostPipeline and render 16-bit FP16 RAW directly in Rust
        final boolean rustRender;

        public Burst(String cameraId, CameraCharacteristics characteristics, TotalCaptureResult result,
                     int rotationDegrees, Style style, List<Frame> frames, CaptureRequest request,
                     boolean vcamPlus, Bitmap viewfinder, boolean samTone, CaptureResult developed,
                     boolean lowHdr, boolean rustRender) {
            this.cameraId = cameraId;
            this.characteristics = characteristics;
            this.result = result;
            this.rotationDegrees = rotationDegrees;
            this.style = style;
            this.frames = frames;
            this.request = request;
            this.vcamPlus = vcamPlus;
            this.viewfinder = viewfinder;
            this.samTone = samTone;
            this.developed = developed;
            this.lowHdr = lowHdr;
            this.rustRender = rustRender;
        }
    }

    // The viewfinder the photo being processed takes its colour from. PROCESSING_LOCK only.
    private static Bitmap viewfinderOfShot;
    // Sam Engine's tone curve for the photo being processed, or null. PROCESSING_LOCK only.
    private static SamTone toneOfShot;
    // Shot ISO for Sam Engine's low-light attenuation. PROCESSING_LOCK only.
    private static int isoOfShot;
    // What the viewfinder colour match did to the last photo, or null
    private static volatile String colourReport;
    // What Sam Engine's tone curve did to the last photo, or null
    private static volatile String toneReport;
    // Whether the active shot renders 16-bit RAW via RustRenderer. PROCESSING_LOCK only.
    private static boolean rustRenderOfShot;
    // Active burst style (PHOTO matches VF tone+colour; NIGHT matches VF colour only). PROCESSING_LOCK only.
    private static Style styleOfShot;
    // What RustRenderer did to the last photo, or null
    private static volatile String renderReport;

    /** Which camera colour the photo [process] last returned was developed with, or null. */
    public static String colourSource() {
        return SamsungColour.source();
    }

    /** What the viewfinder colour match did to the photo [process] last returned, or null. */
    public static String colourReport() {
        return colourReport;
    }

    /** What Sam Engine's tone curve did to the photo [process] last returned, or null. */
    public static String toneReport() {
        return toneReport;
    }

    /** What the minimal Rust RAW renderer did to the photo [process] last returned, or null. */
    public static String renderReport() {
        return renderReport;
    }

    /** Version string of the bundled Rust RAW renderer. */
    public static String rustVersion() {
        return RustRenderer.version();
    }

    private static byte[] extractViewfinderRgba(Bitmap viewfinder, int[] outDims) {
        if (viewfinder == null || outDims == null || outDims.length < 2) return null;
        Bitmap copy = null;
        Bitmap shown = viewfinder;
        try {
            if (viewfinder.getConfig() == Bitmap.Config.HARDWARE) {
                copy = viewfinder.copy(Bitmap.Config.ARGB_8888, false);
                if (copy == null) return null;
                shown = copy;
            }
            int fullW = shown.getWidth();
            int fullH = shown.getHeight();
            if (fullW < 16 || fullH < 16) return null;
            int[] pixels = new int[fullW * fullH];
            shown.getPixels(pixels, 0, fullW, 0, 0, fullW, fullH);

            int top = 0;
            while (top < fullH && emptyLine(pixels, top * fullW, 1, fullW)) top++;
            int bottom = fullH;
            while (bottom > top && emptyLine(pixels, (bottom - 1) * fullW, 1, fullW)) bottom--;
            int left = 0;
            while (left < fullW && emptyLine(pixels, top * fullW + left, fullW, bottom - top)) left++;
            int right = fullW;
            while (right > left && emptyLine(pixels, top * fullW + right - 1, fullW, bottom - top)) right--;

            int shownW = right - left;
            int shownH = bottom - top;
            if (shownW < 16 || shownH < 16) return null;

            int longSide = Math.min(256, Math.max(shownW, shownH));
            int vfW;
            int vfH;
            if (shownW >= shownH) {
                vfW = longSide;
                vfH = Math.max(16, Math.round((float) longSide * shownH / shownW));
            } else {
                vfH = longSide;
                vfW = Math.max(16, Math.round((float) longSide * shownW / shownH));
            }

            byte[] rgba = new byte[vfW * vfH * 4];
            for (int dy = 0; dy < vfH; dy++) {
                int y0 = top + dy * shownH / vfH;
                int y1 = Math.min(bottom, Math.max(y0 + 1, top + (dy + 1) * shownH / vfH));
                int stepY = Math.max(1, (y1 - y0) / 4);
                for (int dx = 0; dx < vfW; dx++) {
                    int x0 = left + dx * shownW / vfW;
                    int x1 = Math.min(right, Math.max(x0 + 1, left + (dx + 1) * shownW / vfW));
                    int stepX = Math.max(1, (x1 - x0) / 4);
                    int sr = 0;
                    int sg = 0;
                    int sb = 0;
                    int cnt = 0;
                    for (int y = y0; y < y1; y += stepY) {
                        int rowOff = y * fullW;
                        for (int x = x0; x < x1; x += stepX) {
                            int p = pixels[rowOff + x];
                            sr += (p >>> 16) & 255;
                            sg += (p >>> 8) & 255;
                            sb += p & 255;
                            cnt++;
                        }
                    }
                    int out = (dy * vfW + dx) * 4;
                    rgba[out] = (byte) ((sr + cnt / 2) / cnt);
                    rgba[out + 1] = (byte) ((sg + cnt / 2) / cnt);
                    rgba[out + 2] = (byte) ((sb + cnt / 2) / cnt);
                    rgba[out + 3] = (byte) 255;
                }
            }
            outDims[0] = vfW;
            outDims[1] = vfH;
            return rgba;
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to read viewfinder bitmap for Rust render", e);
            return null;
        } finally {
            if (copy != null) copy.recycle();
        }
    }

    private static boolean emptyLine(int[] pixels, int first, int stride, int length) {
        for (int i = 0; i < length; i += 4) {
            int p = pixels[first + i * stride];
            if ((p >>> 24) != 0 && (p & 0xFFFFFF) != 0) return false;
        }
        return true;
    }

    /**
     * Called by HDRX (patched in by PatchPhotonSources) right after ESD4D merge produces the
     * normalized 16-bit FP16 Bayer buffer. When Rust render is enabled, demosaics and tone-maps
     * directly in Rust, writes Q98 JPEG + EXIF, and returns true so Photon's PostPipeline is skipped.
     */
    public static boolean renderWithRust(
            ByteBuffer rawF16,
            Parameters params,
            Path baseFile,
            ParseExif.ExifData exifData,
            ProcessingEventsListener listener,
            ProcessorBase.ProcessingCallback callback) {
        if (!rustRenderOfShot || rawF16 == null || params == null || params.rawSize == null) {
            return false;
        }
        if (!RustRenderer.isAvailable()) {
            Log.w(TAG, "RustRenderer native library unavailable, falling back to Photon PostPipeline");
            return false;
        }
        int width = params.rawSize.x;
        int height = params.rawSize.y;
        if (width < 4 || height < 4) return false;

        float[] whitePoint = params.whitePoint != null && params.whitePoint.length >= 3
                ? params.whitePoint : new float[]{1f, 1f, 1f};
        float[] sensorToProPhoto = params.sensorToProPhoto != null && params.sensorToProPhoto.length >= 9
                ? params.sensorToProPhoto : new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        float[] displayMatrix = params.CCT != null
                ? params.CCT.matrixFor(whitePoint) : params.proPhotoToSRGB;
        if (displayMatrix == null || displayMatrix.length < 9) {
            displayMatrix = new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        }
        float[] gainMap = params.hasGainMap ? params.gainMap : null;
        int mapW = params.mapSize != null ? params.mapSize.x : 0;
        int mapH = params.mapSize != null ? params.mapSize.y : 0;

        int[] vfDims = new int[2];
        byte[] vfRgba = extractViewfinderRgba(viewfinderOfShot, vfDims);
        boolean vfMatchTone = (styleOfShot != Style.NIGHT);
        String[] vfReport = new String[1];

        long startMs = System.currentTimeMillis();
        ByteBuffer rgba = ByteBuffer.allocateDirect(width * height * 4);
        int rc = RustRenderer.renderFp16BayerWithViewfinder(
                rawF16, width, height, params.cfaPattern, params.cameraRotation, params.mirror,
                whitePoint, gainMap, mapW, mapH, sensorToProPhoto, displayMatrix,
                vfRgba, vfDims[0], vfDims[1], vfMatchTone, rgba, vfReport);
        if (rc != 0) {
            Log.w(TAG, "RustRenderer failed (rc=" + rc + "), falling back to Photon PostPipeline");
            return false;
        }
        if (vfReport[0] != null && !vfReport[0].isEmpty()) {
            colourReport = vfReport[0];
        }

        int rot = ((params.cameraRotation % 360) + 360) % 360;
        int outW = (rot == 90 || rot == 270) ? height : width;
        int outH = (rot == 90 || rot == 270) ? width : height;

        Path dest = Paths.get(baseFile.toAbsolutePath() + ".jpg");
        Bitmap bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        try {
            rgba.rewind();
            bitmap.copyPixelsFromBuffer(rgba);
            try (FileOutputStream fos = new FileOutputStream(dest.toFile())) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 98, fos)) {
                    throw new IOException("Bitmap.compress returned false");
                }
            }
            if (exifData != null) {
                ImageSaver.Util.writeJpegExif(dest, outW, outH, 98, exifData);
            }
        } catch (Throwable t) {
            Log.w(TAG, "RustRenderer JPEG write failed, falling back to Photon PostPipeline", t);
            return false;
        } finally {
            bitmap.recycle();
        }

        long elapsedMs = System.currentTimeMillis() - startMs;
        renderReport = "Rust " + RustRenderer.version() + " (" + outW + "x" + outH + ", " + elapsedMs + "ms)";
        Log.d(TAG, "Rust RAW render finished: " + renderReport);
        try {
            listener.onProcessingFinished("Rust RAW Render Finished");
            listener.notifyImageSavedStatus(true, dest);
        } catch (Exception e) {
            Log.w(TAG, "RustRenderer listener notification failed", e);
        }
        callback.onFinished();
        return true;
    }

    private static final String[] LOW_HDR_KEYS = new String[]{
            "pref_tunable_locallaplacian2_enabled",
            "pref_tunable_locallaplacian2_detail",
            "pref_tunable_autoexposurecurve_gainmax",
            "pref_tunable_autoexposurecurve_target",
            "pref_tunable_autoexposurecurve_whiteapply",
            "pref_tunable_autoexposurecurve_adaptivewhitepointenable",
            "pref_tunable_moderninitial_basecontrast",
    };

    private static void applyLowHdrTunables(boolean lowHdr, Settings settings) {
        SharedPreferences prefs = PhotonCamera.getSettingsManagerStatic().getDefaultPreferences();
        SharedPreferences.Editor ed = prefs.edit();
        if (lowHdr) {
            settings.shadows = 0.0;
            ed.putBoolean("pref_tunable_locallaplacian2_enabled", false);
            ed.putString("pref_tunable_locallaplacian2_detail", "0.0");
            ed.putString("pref_tunable_autoexposurecurve_gainmax", "1.35");
            ed.putString("pref_tunable_autoexposurecurve_target", "104.0");
            ed.putString("pref_tunable_autoexposurecurve_whiteapply", "0.2");
            ed.putBoolean("pref_tunable_autoexposurecurve_adaptivewhitepointenable", false);
            ed.putString("pref_tunable_moderninitial_basecontrast", "0.05");
        } else {
            for (String key : LOW_HDR_KEYS) ed.remove(key);
        }
        ed.commit();
    }

    /**
     * Called by HDRX (patched in by PatchPhotonSources) with the rendered photo, right before it
     * is encoded: the viewfinder's colour first, then Sam Engine's tone. A failure here only
     * costs the photo that step.
     */
    public static void beforeEncode(NativeFrame rendered) {
        Bitmap viewfinder = viewfinderOfShot;
        SamTone tone = toneOfShot;
        if (viewfinder == null && tone == null) return;
        ByteBuffer pixels;
        try {
            pixels = rendered.basePixels();
        } catch (RuntimeException e) {
            Log.w(TAG, "rendered pixels unavailable, photo kept as rendered", e);
            return;
        }
        if (viewfinder != null) {
            try {
                colourReport = ViewfinderColour.match(pixels, rendered.width(), rendered.height(),
                        viewfinder);
            } catch (RuntimeException e) {
                Log.w(TAG, "photo kept its own colour", e);
                colourReport = "failed: " + e;
            }
        }
        if (tone != null) {
            try {
                toneReport = tone.apply(pixels, rendered.width(), rendered.height(), isoOfShot);
            } catch (RuntimeException e) {
                Log.w(TAG, "photo kept its own tone", e);
                toneReport = "failed: " + e;
            }
        }
    }

    private static final Object PROCESSING_LOCK = new Object();
    // PhotonCamera's handheld limits (private constants of IsoExpoSelector).
    private static final long NIGHT_RAMP_START_NS = ExposureIndex.sec / 8;
    private static final long NIGHT_LONGEST_NS = ExposureIndex.sec / 3;
    private static final long PHOTO_RAMP_START_NS = ExposureIndex.sec / 30;
    private static final long PHOTO_LONGEST_NS = ExposureIndex.sec / 15;
    // The front camera has no optical stabilization and a face moves: its longest shutters
    private static final long FRONT_NIGHT_LONGEST_NS = ExposureIndex.sec / 10;
    private static final long FRONT_PHOTO_LONGEST_NS = ExposureIndex.sec / 30;
    private static final double SHUTTER_RAMP_STOPS = 4.0;
    // Photo mode spends less of the ISO range before it trades ISO for shutter
    private static final double NIGHT_ISO_SCALE = 7000.0;
    private static final double PHOTO_ISO_SCALE = 3000.0;
    private static final double BRACKET_LIGHT = 4.0;
    private static final double WB_NORM = 6.0;
    private static final double WB_CLIPPED = 0.95;
    private static final double WB_DARKEST = 0.002;
    private static final double WB_TEMPERATURE_SHARE = 0.75;
    private static final int WB_FEWEST_SAMPLES = 500;
    private static final double WB_LOWEST = 0.2;
    private static final double WB_HIGHEST = 5.0;

    /** The longest shutters and the frame counts, which tell the engines' bursts apart. */
    static class Limits {
        final long nightNs;
        final long frontNightNs;
        final long photoNs;
        final long frontPhotoNs;

        Limits(long nightNs, long frontNightNs, long photoNs, long frontPhotoNs) {
            this.nightNs = nightNs;
            this.frontNightNs = frontNightNs;
            this.photoNs = photoNs;
            this.frontPhotoNs = frontPhotoNs;
        }

        int frames(Style style, boolean front, int meteredIso, int analogIso, int maxFrames) {
            return frameCount(style, meteredIso, analogIso, maxFrames);
        }
    }

    private static final Limits PHOTON_LIMITS = new Limits(NIGHT_LONGEST_NS,
            FRONT_NIGHT_LONGEST_NS, PHOTO_LONGEST_NS, FRONT_PHOTO_LONGEST_NS);

    private PhotonEngine() {
    }

    /**
     * The burst PhotonCamera shoots in this mode for a scene that auto exposure metered at this
     * time and ISO. Night keeps about the same total with a longer shutter and a lower ISO, so
     * that the sensor collects the light instead of amplifying a short shot; photo stays short
     * enough for a moving hand and takes fewer frames in good light.
     */
    public static Plan plan(Style style, CameraCharacteristics characteristics, float zoom,
                            long meteredTimeNs, int meteredIso, int maxFrames, boolean bracketing) {
        return plan(style, characteristics, zoom, meteredTimeNs, meteredIso, maxFrames, bracketing,
                PHOTON_LIMITS);
    }

    static Plan plan(Style style, CameraCharacteristics characteristics, float zoom,
                     long meteredTimeNs, int meteredIso, int maxFrames, boolean bracketing,
                     Limits limits) {
        Range<Long> times = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> isos = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Integer analog = characteristics.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY);
        if (times == null || isos == null || analog == null) {
            return new Plan(meteredTimeNs, meteredIso, maxFrames);
        }

        // The steps of IsoExpoSelector.GenerateExpoPair, without the gyro and the exposure
        // compensation. That method reads the metering from Photon's own camera controller,
        // so it cannot be called from here.
        IsoExpoSelector.ExpoPair pair = new IsoExpoSelector.ExpoPair(
                meteredTimeNs, times.getLower(), times.getUpper(),
                meteredIso, isos.getLower(), isos.getUpper(), analog);
        pair.normalizeiso100();
        Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
        boolean front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
        if (style == Style.NIGHT) {
            long longest = front ? limits.frontNightNs : limits.nightNs;
            pair.applyShutterPriorityCurve(Math.min(NIGHT_RAMP_START_NS, longest), longest,
                    SHUTTER_RAMP_STOPS);
            if (pair.normalizedIso() >= 12700.0 / NIGHT_ISO_SCALE) pair.ReduceIso();
            pair.capExposurePreservingEnergy(longest);
        } else {
            // A longer lens shakes more: the reciprocal rule from a 24 mm baseline
            double scale = Math.min(focalScale(characteristics, zoom), 1.0);
            long longest = (long) ((front ? limits.frontPhotoNs : limits.photoNs) * scale);
            long rampStart = Math.min((long) (PHOTO_RAMP_START_NS * scale), longest);
            pair.applyShutterPriorityCurve(rampStart, longest, SHUTTER_RAMP_STOPS);
            if (pair.normalizedIso() >= 12700.0 / PHOTO_ISO_SCALE) pair.ReduceIso();
        }
        // Photon's "Normal" bracketing: every third frame takes 4x the light, longer where the
        // sensor allows, else at a higher ISO. HDRX finds those frames by their exposure and
        // takes the shadows from them.
        IsoExpoSelector.ExpoPair bright = new IsoExpoSelector.ExpoPair(pair);
        if (bracketing) bright.ExpoCompensateLowerExpo2(1.0 / BRACKET_LIGHT);
        pair.denormalizeSystem();
        bright.denormalizeSystem();
        return new Plan(pair.exposure, pair.iso,
                limits.frames(style, front, meteredIso, analog, maxFrames),
                bright.exposure, bright.iso);
    }

    // FrameNumberSelector.getFrames: a bright scene needs fewer frames to lose its noise
    private static int frameCount(Style style, int meteredIso, int analogIso, int maxFrames) {
        if (style == Style.NIGHT) return maxFrames;
        double frames = Math.exp(1.3595 + 1.0020 * meteredIso / analogIso) / 9 * maxFrames;
        return Math.min(Math.max((int) frames, Math.min(8, maxFrames)), maxFrames);
    }

    // IsoExpoSelector.getDynamicScalingFactor, zoom included. Photon then scales it by how
    // steady the hand is, read from its gyro (0.25x to 4x); without the gyro, Vcam credits
    // optical stabilization with a fixed 2x instead.
    private static double focalScale(CameraCharacteristics characteristics, float zoom) {
        float[] focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF sensor = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focalLengths == null || focalLengths.length == 0 || sensor == null) return 1.0;
        double focal35mm = 36.0 / sensor.getWidth() * focalLengths[0] * Math.max(zoom, 1f);
        double scale = 24.0 / Math.max(focal35mm, 10.0);
        int[] stabilization = characteristics.get(
                CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        boolean stabilized = false;
        if (stabilization != null) {
            for (int mode : stabilization) {
                if (mode == CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) stabilized = true;
            }
        }
        if (stabilized) scale *= 2.0;
        return Math.max(0.2, Math.min(scale, 2.5));
    }

    /**
     * Vcam's own white balance, for light the camera misjudges, such as the yellow-green of street
     * lights at night. The neutral point of a RAW frame by "shades of gray": the 6-norm mean of
     * each colour, which leans on the bright parts where the light shows best. Clipped and nearly
     * black pixels are left out, and so is the outer tenth of the frame, where lens shading tints
     * the colour. The green-magenta tint is taken from this estimate whole, the blue-amber
     * temperature three quarters of the way from the camera's own, so warm light stays a little
     * warm. Returns {R/G, 1, B/G}, or null when the frame gives too little to go by.
     */
    @WorkerThread
    public static float[] neutralPoint(CameraCharacteristics characteristics, CaptureResult result,
                                       Frame frame) {
        ImageFrame image = frame.image;
        int width = image.width;
        int height = image.height;
        if (image.buffer == null || image.packedBits > 0 || image.binned) return null;
        ByteBuffer bytes = image.buffer.duplicate().order(ByteOrder.nativeOrder());
        ((java.nio.Buffer) bytes).rewind();
        ShortBuffer pixels = bytes.asShortBuffer();
        if (pixels.capacity() < width * height) return null;

        Integer cfa = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        if (cfa == null) return null;
        // Position of red and blue in the 2x2 quad, row by row; the other two are green
        int red;
        int blue;
        switch (cfa) {
            case CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB: red = 0; blue = 3; break;
            case CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG: red = 1; blue = 2; break;
            case CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG: red = 2; blue = 1; break;
            case CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR: red = 3; blue = 0; break;
            default: return null;
        }

        float[] black = new float[4];
        float[] dynamicBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        BlackLevelPattern pattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        for (int i = 0; i < 4; i++) {
            if (dynamicBlack != null && dynamicBlack.length == 4) {
                black[i] = dynamicBlack[i];
            } else if (pattern != null) {
                black[i] = pattern.getOffsetForIndex(i % 2, i / 2);
            }
        }
        Integer whiteValue = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if (whiteValue == null) whiteValue = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        if (whiteValue == null) return null;
        double range = whiteValue - (black[0] + black[1] + black[2] + black[3]) / 4;
        if (range <= 0) return null;

        // About 40 000 quads, on even rows and columns so the colour filter stays in step
        int step = Math.max(2, (int) Math.sqrt((double) width * height / 4 / 40_000) * 2);
        int left = width / 10 & ~1;
        int top = height / 10 & ~1;
        double clipped = WB_CLIPPED * range;
        double dark = WB_DARKEST * range;
        double sumRed = 0;
        double sumGreen = 0;
        double sumBlue = 0;
        int count = 0;
        float[] quad = new float[4];
        for (int y = top; y + 1 < height - top; y += step) {
            for (int x = left; x + 1 < width - left; x += step) {
                quad[0] = (pixels.get(y * width + x) & 0xFFFF) - black[0];
                quad[1] = (pixels.get(y * width + x + 1) & 0xFFFF) - black[1];
                quad[2] = (pixels.get((y + 1) * width + x) & 0xFFFF) - black[2];
                quad[3] = (pixels.get((y + 1) * width + x + 1) & 0xFFFF) - black[3];
                if (quad[0] >= clipped || quad[1] >= clipped || quad[2] >= clipped || quad[3] >= clipped) {
                    continue;
                }
                double r = Math.max(quad[red], 0) / range;
                double b = Math.max(quad[blue], 0) / range;
                double g = Math.max(quad[0] + quad[1] + quad[2] + quad[3] - quad[red] - quad[blue], 0)
                        / 2 / range;
                if ((r + 2 * g + b) / 4 < WB_DARKEST) continue;
                sumRed += Math.pow(r, WB_NORM);
                sumGreen += Math.pow(g, WB_NORM);
                sumBlue += Math.pow(b, WB_NORM);
                count++;
            }
        }
        if (count < WB_FEWEST_SAMPLES || sumGreen <= 0 || sumRed <= 0 || sumBlue <= 0) return null;
        double green = Math.pow(sumGreen, 1 / WB_NORM);
        double ownRed = Math.pow(sumRed, 1 / WB_NORM) / green;
        double ownBlue = Math.pow(sumBlue, 1 / WB_NORM) / green;

        // Tint and temperature, as logs of the neutral point with green at 1
        double tint = -(Math.log(ownRed) + Math.log(ownBlue)) / 2;
        double temperature = (Math.log(ownBlue) - Math.log(ownRed)) / 2;
        Rational[] camera = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
        if (camera != null && camera.length == 3 && camera[0].floatValue() > 0
                && camera[1].floatValue() > 0 && camera[2].floatValue() > 0) {
            double cameraRed = camera[0].doubleValue() / camera[1].doubleValue();
            double cameraBlue = camera[2].doubleValue() / camera[1].doubleValue();
            double cameraTemperature = (Math.log(cameraBlue) - Math.log(cameraRed)) / 2;
            temperature = cameraTemperature + WB_TEMPERATURE_SHARE * (temperature - cameraTemperature);
        }
        float neutralRed = (float) clamp(Math.exp(-tint - temperature), WB_LOWEST, WB_HIGHEST);
        float neutralBlue = (float) clamp(Math.exp(-tint + temperature), WB_LOWEST, WB_HIGHEST);
        Log.d(TAG, "white balance from " + count + " quads: own R/G " + (float) ownRed + " B/G "
                + (float) ownBlue + ", camera " + Arrays.toString(camera) + ", used R/G "
                + neutralRed + " B/G " + neutralBlue);
        return new float[]{neutralRed, 1f, neutralBlue};
    }

    private static double clamp(double value, double lowest, double highest) {
        return Math.max(lowest, Math.min(highest, value));
    }

    /** Loads settings and device profiles and starts compiling the Vulkan pipelines. */
    @MainThread
    public static void init(Context context) {
        PhotonCamera.attachAsLibrary(context);
    }

    /** Waits for the Vulkan pipelines. False means this device cannot run the engine. */
    @WorkerThread
    public static boolean awaitReady() {
        return PhotonCamera.awaitVulkanPipelines();
    }

    /** Loads every native library and waits for Vulkan. Returns a short readable report. */
    @WorkerThread
    public static String selfTest() {
        StringBuilder report = new StringBuilder();
        for (String library : new String[]{"allocator", "dngCreator", "ncnnMl", "halidealign"}) {
            try {
                System.loadLibrary(library);
                report.append(library).append(": OK\n");
            } catch (UnsatisfiedLinkError e) {
                report.append(library).append(": ").append(e.getMessage()).append('\n');
            }
        }
        report.append("Vulkan pipelines: ").append(awaitReady() ? "OK" : "failed");
        return report.toString();
    }

    /**
     * Copies a RAW_SENSOR plane, or the middle 1/zoom of it for a digital zoom, the way
     * PhotonCamera crops a zoomed frame. {@link #init} must have run.
     */
    @WorkerThread
    public static Frame copyFrame(CameraCharacteristics characteristics, ByteBuffer plane,
                                  int width, int height, int rowStride, long timestampNs,
                                  float zoom) {
        Integer cfaValue = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        int cfa = cfaValue != null ? cfaValue : -1;
        ImageFrame image;
        if (zoom > 1.01f) {
            // Even, as ZoomController.computeCropValues: an odd edge shifts the colour filter
            int cropWidth = (int) (width / zoom) & ~1;
            int cropHeight = (int) (height / zoom) & ~1;
            ZoomController.CropRegion crop = new ZoomController.CropRegion(
                    (width - cropWidth) / 2 & ~1, (height - cropHeight) / 2 & ~1,
                    cropWidth, cropHeight, width, height);
            image = ImageFrame.fromCrop(plane, ImageFormat.RAW_SENSOR, width, height, rowStride, 2,
                    crop, false, cfa);
            if (image == null) throw new IllegalStateException("No memory for a RAW frame");
        } else {
            image = new ImageFrame(plane, ImageFormat.RAW_SENSOR, width, rowStride, 0,
                    rowStride * height, cfa, false);
            image.width = width;
            image.height = height;
        }
        image.timestamp = timestampNs;
        return new Frame(image);
    }

    /**
     * Merges a RAW burst into one JPEG with Photon's HDRX pipeline.
     *
     * @param output target file without extension, in a directory the app can write
     * @return the JPEG that was written
     */
    @WorkerThread
    public static File process(Burst burst, File output) throws IOException {
        if (burst.frames.isEmpty()) throw new IOException("Empty burst");
        synchronized (PROCESSING_LOCK) {
            CaptureController.mCameraCharacteristics = burst.characteristics;
            CaptureController.mCaptureResult = burst.result;

            Settings settings = PhotonCamera.getSettings();
            settings.mCameraID = burst.cameraId;
            CameraMode mode = burst.style == Style.NIGHT ? CameraMode.NIGHT : CameraMode.PHOTO;
            settings.selectedMode = mode;
            settings.binning = false;
            settings.ultraHdr = false;
            settings.frameCount = burst.frames.size();
            Allocator.binning = false;
            // Photon's capture code records the burst size here; the noise model divides by it.
            FrameNumberSelector.frameCount = burst.frames.size();
            FrameNumberSelector.throwCount = 0;

            // VcamPlus's look for this camera side, which lifts a selfie's face out of shade,
            // or Photon's own
            Context context = PhotonCamera.getAppContext();
            Integer facing = burst.characteristics.get(CameraCharacteristics.LENS_FACING);
            boolean front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            String look = null;
            if (burst.vcamPlus && !burst.rustRender) {
                int lift = front ? VcamPlus.faceLift(burst.characteristics, burst.result,
                        burst.frames.get(0).image) : 0;
                look = VcamPlus.writeLook(context, front, lift, !burst.samTone);
            }
            VcamPlus.select(context, look);
            viewfinderOfShot = (burst.vcamPlus || burst.rustRender) ? burst.viewfinder : null;
            colourReport = null;
            toneReport = null;
            renderReport = null;
            double prevShadows = settings.shadows;
            applyLowHdrTunables(burst.lowHdr, settings);
            rustRenderOfShot = burst.rustRender;
            styleOfShot = burst.style;
            SamsungColour.begin(burst.vcamPlus || burst.rustRender, burst.result, burst.developed);
            toneOfShot = burst.samTone ? SamTone.forSide(front) : null;
            Integer iso = burst.result != null
                    ? burst.result.get(CaptureResult.SENSOR_SENSITIVITY) : null;
            isoOfShot = iso != null ? iso : 0;

            ArrayList<ImageFrame> frames = new ArrayList<>();
            HashMap<Long, Double> exposures = new HashMap<>();
            Outcome outcome = new Outcome();
            try {
                prepareFrames(burst, frames, exposures);

                ParseExif.ExifData exif = new ParseExif.ExifData();
                HdrxProcessor processor = new HdrxProcessor(outcome);
                processor.configure(ImageFormatConfig.SAVE_JPEG, mode);
                processor.start(new File(output.getPath() + ".dng").toPath(), output.toPath(), exif,
                        new ArrayList<>(), frames, exposures, CaptureController.RAW_FORMAT,
                        burst.rotationDegrees, burst.characteristics, burst.result,
                        burst.request != null ? burst.request : burst.result.getRequest(), outcome);
            } finally {
                settings.shadows = prevShadows;
                rustRenderOfShot = false;
                styleOfShot = null;
                viewfinderOfShot = null;
                toneOfShot = null;
                isoOfShot = 0;
                SamsungColour.end();
                for (ImageFrame frame : frames) {
                    if (frame.buffer != null) frame.close();
                }
            }
            if (outcome.saved == null) {
                throw new IOException(outcome.error != null ? outcome.error : "Nothing was saved");
            }
            return outcome.saved.toFile();
        }
    }

    private static void prepareFrames(Burst burst, ArrayList<ImageFrame> frames,
                                      HashMap<Long, Double> exposures) {
        CameraCharacteristics characteristics = burst.characteristics;
        Range<Long> times = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> isos = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Integer analog = characteristics.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY);

        // HDRX sorts the frames by timestamp and then takes the exposure pairs by position.
        ArrayList<Frame> ordered = new ArrayList<>(burst.frames);
        ordered.sort(Comparator.comparingLong(Frame::timestampNs));

        IsoExpoSelector.fullpairs.clear();
        for (Frame frame : ordered) {
            frames.add(frame.image);
            exposures.put(frame.timestampNs(), (double) frame.exposureTimeNs * frame.iso);
            IsoExpoSelector.fullpairs.add(new IsoExpoSelector.ExpoPair(
                    frame.exposureTimeNs,
                    times != null ? times.getLower() : frame.exposureTimeNs,
                    times != null ? times.getUpper() : frame.exposureTimeNs,
                    frame.iso,
                    isos != null ? isos.getLower() : frame.iso,
                    isos != null ? isos.getUpper() : frame.iso,
                    analog != null ? analog : frame.iso));
        }
    }

    /** HDRX reports synchronously through callbacks; collect what it said. */
    private static final class Outcome
            implements ProcessingEventsListener, ProcessorBase.ProcessingCallback {
        Path saved;
        String error;

        @Override
        public void notifyImageSavedStatus(boolean ok, Path savedFilePath) {
            if (ok) saved = savedFilePath;
        }

        @Override
        public void onProcessingError(Object message) {
            error = String.valueOf(message);
        }

        @Override
        public void onProcessingStarted(String processName) {
        }

        @Override
        public void onProcessingChanged(Object message) {
        }

        @Override
        public void onProcessingFinished(Object message) {
        }

        @Override
        public void onStarted() {
        }

        @Override
        public void onFailed() {
        }

        @Override
        public void onFinished() {
        }
    }
}
