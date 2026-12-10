package com.vcam.photon;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.TotalCaptureResult;
import android.util.Range;

import androidx.annotation.MainThread;
import androidx.annotation.WorkerThread;

import com.particlesdevs.photoncamera.api.CameraMode;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CaptureController;
import com.particlesdevs.photoncamera.processing.ImageFrame;
import com.particlesdevs.photoncamera.processing.ProcessingEventsListener;
import com.particlesdevs.photoncamera.processing.encoder.ImageFormatConfig;
import com.particlesdevs.photoncamera.processing.parameters.FrameNumberSelector;
import com.particlesdevs.photoncamera.processing.parameters.IsoExpoSelector;
import com.particlesdevs.photoncamera.processing.processor.HdrxProcessor;
import com.particlesdevs.photoncamera.processing.processor.ProcessorBase;
import com.particlesdevs.photoncamera.util.Allocator;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

/**
 * The only entry point from Vcam into the PhotonCamera engine. Photon keeps its state in
 * statics, so everything it needs is set here before each call.
 */
public final class PhotonEngine {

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

    /** A RAW burst from one camera, with the metadata of one of its frames. */
    public static final class Burst {
        final String cameraId;
        final CameraCharacteristics characteristics;
        final TotalCaptureResult result;
        final int rotationDegrees;
        final List<Frame> frames;

        public Burst(String cameraId, CameraCharacteristics characteristics, TotalCaptureResult result,
                     int rotationDegrees, List<Frame> frames) {
            this.cameraId = cameraId;
            this.characteristics = characteristics;
            this.result = result;
            this.rotationDegrees = rotationDegrees;
            this.frames = frames;
        }
    }

    private static final Object PROCESSING_LOCK = new Object();

    private PhotonEngine() {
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

    /** Copies a RAW_SENSOR plane. {@link #init} must have run. */
    @WorkerThread
    public static Frame copyFrame(CameraCharacteristics characteristics, ByteBuffer plane,
                                  int width, int height, int rowStride, long timestampNs) {
        Integer cfa = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        ImageFrame image = new ImageFrame(plane, ImageFormat.RAW_SENSOR, width, rowStride, 0,
                rowStride * height, cfa != null ? cfa : -1, false);
        image.width = width;
        image.height = height;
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
            settings.selectedMode = CameraMode.NIGHT;
            settings.binning = false;
            settings.ultraHdr = false;
            settings.frameCount = burst.frames.size();
            Allocator.binning = false;
            // Photon's capture code records the burst size here; the noise model divides by it.
            FrameNumberSelector.frameCount = burst.frames.size();
            FrameNumberSelector.throwCount = 0;

            ArrayList<ImageFrame> frames = new ArrayList<>();
            HashMap<Long, Double> exposures = new HashMap<>();
            Outcome outcome = new Outcome();
            try {
                prepareFrames(burst, frames, exposures);

                ParseExif.ExifData exif = new ParseExif.ExifData();
                HdrxProcessor processor = new HdrxProcessor(outcome);
                processor.configure(ImageFormatConfig.SAVE_JPEG, CameraMode.NIGHT);
                processor.start(new File(output.getPath() + ".dng").toPath(), output.toPath(), exif,
                        new ArrayList<>(), frames, exposures, CaptureController.RAW_FORMAT,
                        burst.rotationDegrees, burst.characteristics, burst.result,
                        burst.result.getRequest(), outcome);
            } finally {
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
