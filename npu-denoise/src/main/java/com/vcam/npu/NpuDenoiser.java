package com.vcam.npu;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.util.Log;

import com.qualcomm.qti.QnnDelegate;

import org.tensorflow.lite.Delegate;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.gpu.CompatibilityList;
import org.tensorflow.lite.gpu.GpuDelegate;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * NAFNet (Chen et al. 2022, trained on SIDD's phone photos) on finished photos, in
 * 256 pixel tiles: Qualcomm's QNN delegate on the Hexagon NPU in fp16, else the GPU. The NPU's
 * first run compiles the network, which takes a while; prepare() does it in the background and
 * QNN caches the result, so later runs start at once. Everything runs on one thread of its own (the
 * GPU delegate must run where it was made).
 */
public final class NpuDenoiser {
    private static final String TAG = "NpuDenoiser";
    private static final String MODEL = "nafnet_sidd_width32_fp16.tflite";
    // Bump when the model changes: QNN keeps the compiled network under this name
    private static final String MODEL_TOKEN = "nafnet_sidd_w32_fp16_1";
    private static final int TILE = 256;
    private static final int OVERLAP = 32;
    // denoisePhoto: runs when the photo's luma noise (8-bit levels, the 20% quantile of its
    // blocks) is at least RUN_ABOVE; skips tiles whose own (25% quantile) is under SKIP_BELOW
    private static final float PHOTO_QUANTILE = 0.2f;
    private static final float TILE_QUANTILE = 0.25f;
    private static final float RUN_ABOVE = 1.1f;
    private static final float SKIP_BELOW = 0.95f;
    // Conservative blend + per-tile cap so NAFNet cleans noise without smudging skin, hair, or text
    private static final float STRENGTH_BASE = 0.22f;
    private static final float STRENGTH_SLOPE = 0.12f;
    private static final float STRENGTH_MAX = 0.52f;
    private static final float MAX_LUMA_DELTA = 0.035f;

    private static NpuDenoiser instance;

    private final Context context;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "NpuDenoiser");
        t.setPriority(Thread.NORM_PRIORITY + 1);
        return t;
    });
    private Future<?> loading;
    private Interpreter interpreter;
    private Delegate delegate;
    private volatile String backend = "none";
    private volatile String failure;
    private static final long RETRY_COOLDOWN_MS = 10_000L;

    private volatile boolean ready;
    private volatile long loadMs;
    private volatile long lastFailureMs;

    private NpuDenoiser(Context context) {
        this.context = context.getApplicationContext();
    }

    public static synchronized NpuDenoiser get(Context context) {
        if (instance == null) instance = new NpuDenoiser(context);
        return instance;
    }

    /** Loads and compiles the network in the background; retries after cooldown if a prior load failed. */
    public synchronized void prepare() {
        if (loading != null) return;
        if (!ready && lastFailureMs > 0
                && System.currentTimeMillis() - lastFailureMs < RETRY_COOLDOWN_MS) {
            return;
        }
        loading = worker.submit(this::load);
    }

    public boolean isReady() {
        return ready;
    }

    /** "NPU", "GPU" or "none" */
    public String backend() {
        return backend;
    }

    /** Why there is no backend, if there is none */
    public String failure() {
        return failure;
    }

    /** What denoisePhoto did: whether the pixels changed, and a line for the photo's EXIF */
    public static final class Outcome {
        public final boolean changed;
        public final String report;

        Outcome(boolean changed, String report) {
            this.changed = changed;
            this.report = report;
        }
    }

    /**
     * Any finished photo (RGB or RGBA bytes, ch 3 or 4, rows packed): measures its noise and
     * denoises in place only where there is noise, more the noisier it is. Runs only on the NPU;
     * the GPU takes about 30 s for 12 MP, too slow for every photo. Never waits for the compile.
     */
    public Outcome denoisePhoto(ByteBuffer pixels, int w, int h, int ch)
            throws InterruptedException, ExecutionException {
        prepare();
        if (!ready) {
            return new Outcome(false, "not ready (" + backend
                    + (failure != null ? ", " + failure : "") + ")");
        }
        if (!"NPU".equals(backend)) return new Outcome(false, "skipped on " + backend + " (slow)");
        Future<Outcome> run = worker.submit(() -> {
            if (!ready) return new Outcome(false, "not ready");
            long start = System.nanoTime();
            NoiseGrid grid = NoiseGrid.measure(pixels, w, h, ch);
            float noise = grid.noise(0, 0, w, h, PHOTO_QUANTILE);
            long measureMs = (System.nanoTime() - start) / 1_000_000;
            String measured = String.format(java.util.Locale.ROOT, "noise %.2f", noise);
            if (noise < RUN_ABOVE) {
                return new Outcome(false, "skipped, " + measured + " (measure " + measureMs + " ms)");
            }
            float strength = Math.min(STRENGTH_MAX, STRENGTH_BASE + STRENGTH_SLOPE * noise);
            int[] counts = new int[2];
            try {
                long ms = run(pixels, w, h, ch, strength, grid, SKIP_BELOW, counts);
                return new Outcome(counts[0] > 0, String.format(java.util.Locale.ROOT,
                        "%s %d ms, %s, strength %.2f, %d tiles, %d clean (measure %d ms)",
                        backend, ms, measured, strength, counts[0], counts[1], measureMs));
            } catch (RuntimeException e) {
                failure = backend + " failed: " + e.getMessage();
                Log.e(TAG, "NPU denoiser: " + failure, e);
                closeBackend();
                throw e;
            }
        });
        return run.get();
    }

    /**
     * For the settings' test button: waits for the compile, then times a few tiles of noise.
     * Blocks; call it off the main thread.
     */
    public String selfTest() throws InterruptedException, ExecutionException {
        Future<?> load;
        synchronized (this) {
            prepare();
            load = loading;
        }
        long start = System.nanoTime();
        load.get();
        long waited = (System.nanoTime() - start) / 1_000_000;
        StringBuilder report = new StringBuilder();
        try {
            int[] v = QnnDelegate.getVersion();
            if (v != null && v.length >= 3) {
                report.append("QNN ").append(v[0]).append('.').append(v[1]).append('.').append(v[2]).append('\n');
            }
        } catch (Throwable t) {
            report.append("QNN version unknown: ").append(t).append('\n');
        }
        report.append("Backend: ").append(backend).append('\n');
        report.append("Prepared in ").append(loadMs).append(" ms (waited ").append(waited).append(" ms)\n");
        if (failure != null) report.append("Note: ").append(failure).append('\n');
        if (!ready) return report.append("Not ready").toString();
        Future<String> run = worker.submit(() -> {
            ByteBuffer input = floatBuffer(3 * TILE * TILE);
            ByteBuffer output = floatBuffer(3 * TILE * TILE);
            FloatBuffer in = input.asFloatBuffer();
            java.util.Random random = new java.util.Random(1);
            for (int i = 0; i < 3 * TILE * TILE; i++) {
                in.put(0.4f + 0.05f * (float) random.nextGaussian());
            }
            int runs = 6;
            long t0 = System.nanoTime();
            for (int i = 0; i < runs; i++) {
                input.rewind();
                output.rewind();
                interpreter.run(input, output);
            }
            long perTile = (System.nanoTime() - t0) / 1_000_000 / runs;
            // run() leaves the position at the end: the view would be empty
            output.rewind();
            FloatBuffer out = output.asFloatBuffer();
            double sum = 0, sq = 0;
            for (int i = 0; i < 3 * TILE * TILE; i++) {
                float v = out.get(i);
                sum += v;
                sq += v * v;
            }
            double mean = sum / (3 * TILE * TILE);
            double sd = Math.sqrt(Math.max(sq / (3 * TILE * TILE) - mean * mean, 0));
            return perTile + " ms per 256 px tile (12 MP: about " + perTile * 266 / 1000
                    + " s)\nNoise 0.050 in, " + String.format(java.util.Locale.ROOT, "%.4f", sd)
                    + " out (mean " + String.format(java.util.Locale.ROOT, "%.3f", mean) + ")";
        });
        return report.append(run.get()).toString();
    }

    private void load() {
        long start = System.nanoTime();
        MappedByteBuffer model;
        try {
            model = map(MODEL);
        } catch (IOException e) {
            failure = "no model: " + e.getMessage();
            Log.e(TAG, "NPU denoiser: " + failure);
            return;
        }
        if (tryNpu(model) || tryGpu(model)) {
            try {
                // The first run compiles and caches the network
                ByteBuffer input = floatBuffer(3 * TILE * TILE);
                ByteBuffer output = floatBuffer(3 * TILE * TILE);
                interpreter.run(input, output);
                ready = true;
                loadMs = (System.nanoTime() - start) / 1_000_000;
                Log.i(TAG, "NPU denoiser on " + backend + ", ready in " + loadMs + " ms");
            } catch (RuntimeException e) {
                failure = backend + " run failed: " + e.getMessage();
                Log.e(TAG, "NPU denoiser: " + failure, e);
                closeBackend();
            }
        } else {
            Log.w(TAG, "NPU denoiser: no backend (" + failure + ")");
            lastFailureMs = System.currentTimeMillis();
            synchronized (this) {
                loading = null;
            }
        }
    }

    private boolean tryNpu(MappedByteBuffer model) {
        QnnDelegate qnn = null;
        try {
            if (!QnnDelegate.checkCapability(QnnDelegate.Capability.HTP_RUNTIME_FP16)) {
                failure = "the NPU runs no fp16";
                return false;
            }
            QnnDelegate.Options options = new QnnDelegate.Options();
            options.setBackendType(QnnDelegate.Options.BackendType.HTP_BACKEND);
            // The Hexagon side loads its half of QNN from here (the app's native libraries are
            // extracted at install for this)
            options.setSkelLibraryDir(context.getApplicationInfo().nativeLibraryDir);
            options.setHtpPrecision(QnnDelegate.Options.HtpPrecision.HTP_PRECISION_FP16);
            options.setHtpPerformanceMode(QnnDelegate.Options.HtpPerformanceMode.HTP_PERFORMANCE_BURST);
            // Not the cache directory: a lost compile costs about a minute
            File cache = new File(context.getNoBackupFilesDir(), "qnn");
            if (cache.isDirectory() || cache.mkdirs()) {
                options.setCacheDir(cache.getAbsolutePath());
                options.setModelToken(MODEL_TOKEN);
            }
            qnn = new QnnDelegate(options);
            Interpreter.Options interpreterOptions = new Interpreter.Options();
            interpreterOptions.addDelegate(qnn);
            interpreter = new Interpreter(model, interpreterOptions);
            delegate = qnn;
            backend = "NPU";
            return true;
        } catch (Throwable t) {
            failure = "NPU: " + t;
            Log.w(TAG, "NPU denoiser: QNN unavailable", t);
            if (qnn != null) qnn.close();
            return false;
        }
    }

    private boolean tryGpu(MappedByteBuffer model) {
        GpuDelegate gpu = null;
        try (CompatibilityList compatibility = new CompatibilityList()) {
            if (!compatibility.isDelegateSupportedOnThisDevice()) {
                failure = (failure != null ? failure + "; " : "") + "GPU not supported";
                return false;
            }
            gpu = new GpuDelegate(compatibility.getBestOptionsForThisDevice());
            Interpreter.Options interpreterOptions = new Interpreter.Options();
            interpreterOptions.addDelegate(gpu);
            interpreter = new Interpreter(model, interpreterOptions);
            delegate = gpu;
            backend = "GPU";
            return true;
        } catch (Throwable t) {
            failure = (failure != null ? failure + "; " : "") + "GPU: " + t;
            Log.w(TAG, "NPU denoiser: GPU unavailable", t);
            if (gpu != null) gpu.close();
            return false;
        }
    }

    private void closeBackend() {
        ready = false;
        lastFailureMs = System.currentTimeMillis();
        if (interpreter != null) interpreter.close();
        interpreter = null;
        if (delegate instanceof AutoCloseable) {
            try {
                ((AutoCloseable) delegate).close();
            } catch (Exception ignored) {
                // Nothing left to do
            }
        }
        delegate = null;
        backend = "none";
        synchronized (this) {
            loading = null;
        }
    }

    private static float smoothstep(float t) {
        float c = Math.max(0f, Math.min(1f, t));
        return c * c * (3f - 2f * c);
    }

    private static int[] tileStarts(int size, int step) {
        int count = 1;
        for (int t = 0; Math.min(t, size - TILE) < size - TILE; t += step) count++;
        int[] starts = new int[count];
        int i = 0;
        for (int t = 0; ; t += step) {
            int pos = Math.min(t, size - TILE);
            starts[i++] = pos;
            if (pos == size - TILE) break;
        }
        return starts;
    }

    // Tiles of TILE pixels every TILE - OVERLAP, the last flush with the edge; each tile's output
    // fades in over the left/top overlap and also fades out on right/bottom edges whenever the
    // adjacent tile is skipped as clean, preventing hard 1 px tile seams.
    private long run(ByteBuffer pixels, int w, int h, int ch, float strength, NoiseGrid grid,
                     float skipBelow, int[] counts) {
        long start = System.nanoTime();
        if (w < TILE || h < TILE) return 0;
        final int step = TILE - OVERLAP;
        int[] xs = tileStarts(w, step);
        int[] ys = tileStarts(h, step);
        int nx = xs.length;
        int ny = ys.length;
        boolean[][] active = new boolean[ny][nx];
        float[][] tileStrengths = new float[ny][nx];
        int activeCount = 0;
        for (int iy = 0; iy < ny; iy++) {
            for (int ix = 0; ix < nx; ix++) {
                float tileNoise = grid != null
                        ? grid.noise(xs[ix], ys[iy], TILE, TILE, TILE_QUANTILE)
                        : skipBelow;
                boolean runTile = grid == null || tileNoise >= skipBelow;
                active[iy][ix] = runTile;
                tileStrengths[iy][ix] = grid != null
                        ? Math.min(strength, STRENGTH_BASE + STRENGTH_SLOPE * tileNoise)
                        : strength;
                if (runTile) activeCount++;
            }
        }
        if (activeCount == 0) {
            if (counts != null) {
                counts[0] = 0;
                counts[1] = nx * ny;
            }
            return (System.nanoTime() - start) / 1_000_000;
        }

        ByteBuffer px = pixels.duplicate();
        px.clear();
        // The original, for the input and the blend: native memory, a 12 MP RGBA copy is 48 MB
        ByteBuffer original = ByteBuffer.allocateDirect(w * h * ch);
        px.limit(w * h * ch);
        original.put(px);
        px.clear();
        ByteBuffer inputBytes = floatBuffer(3 * TILE * TILE);
        ByteBuffer outputBytes = floatBuffer(3 * TILE * TILE);
        FloatBuffer input = inputBytes.asFloatBuffer();
        FloatBuffer output = outputBytes.asFloatBuffer();
        float[] in = new float[3 * TILE * TILE];
        float[] out = new float[3 * TILE * TILE];
        byte[] source = new byte[TILE * ch];
        byte[] row = new byte[TILE * ch];
        final int plane = TILE * TILE;
        final int SUB = 32;
        final int GRID = TILE / SUB;
        final float invSub = 1f / (SUB * SUB);
        final float[] dcR = new float[GRID * GRID];
        final float[] dcG = new float[GRID * GRID];
        final float[] dcB = new float[GRID * GRID];
        final float[] subAtten = new float[GRID * GRID];
        int tiles = 0, skipped = 0;
        for (int iy = 0; iy < ny; iy++) {
            int y0 = ys[iy];
            for (int ix = 0; ix < nx; ix++) {
                int x0 = xs[ix];
                if (!active[iy][ix]) {
                    skipped++;
                    continue;
                }
                for (int y = 0; y < TILE; y++) {
                    original.position(((y0 + y) * w + x0) * ch);
                    original.get(source);
                    for (int x = 0; x < TILE; x++) {
                        int p = y * TILE + x;
                        in[p] = (source[ch * x] & 0xFF) * (1f / 255);
                        in[plane + p] = (source[ch * x + 1] & 0xFF) * (1f / 255);
                        in[2 * plane + p] = (source[ch * x + 2] & 0xFF) * (1f / 255);
                    }
                }
                input.clear();
                input.put(in);
                inputBytes.rewind();
                outputBytes.rewind();
                interpreter.run(inputBytes, outputBytes);
                output.clear();
                output.get(out);
                // Guard against QNN HTP FP16 NaN/Inf/out-of-range spikes before blending
                for (int k = 0; k < 3 * plane; k++) {
                    float v = out[k];
                    if (Float.isNaN(v) || Float.isInfinite(v)) {
                        out[k] = in[k];
                    } else if (v < 0f) {
                        out[k] = 0f;
                    } else if (v > 1f) {
                        out[k] = 1f;
                    }
                }
                // Measure 32x32 sub-block DC tint drift and dark periodic-fabric hallucinations
                for (int gy = 0; gy < GRID; gy++) {
                    int sy0 = gy * SUB;
                    for (int gx = 0; gx < GRID; gx++) {
                        int sx0 = gx * SUB;
                        float sumDr = 0f, sumDg = 0f, sumDb = 0f, sumInY = 0f, sumMad = 0f;
                        for (int yy = sy0; yy < sy0 + SUB; yy++) {
                            int rowOff = yy * TILE;
                            for (int xx = sx0; xx < sx0 + SUB; xx++) {
                                int p = rowOff + xx;
                                float ir = in[p];
                                float ig = in[plane + p];
                                float ib = in[2 * plane + p];
                                float dr = out[p] - ir;
                                float dg = out[plane + p] - ig;
                                float db = out[2 * plane + p] - ib;
                                sumDr += dr;
                                sumDg += dg;
                                sumDb += db;
                                sumInY += 0.299f * ir + 0.587f * ig + 0.114f * ib;
                                sumMad += (Math.abs(dr) + Math.abs(dg) + Math.abs(db)) * (1f / 3f);
                            }
                        }
                        int gi = gy * GRID + gx;
                        float mr = sumDr * invSub;
                        float mg = sumDg * invSub;
                        float mb = sumDb * invSub;
                        float inY = sumInY * invSub;
                        float mad = sumMad * invSub;
                        float maxDc = Math.max(Math.abs(mr), Math.max(Math.abs(mg), Math.abs(mb)));
                        dcR[gi] = mr;
                        dcG[gi] = mg;
                        dcB[gi] = mb;
                        if (inY < 0.16f && (mad > 0.055f || maxDc > 0.015f)) {
                            float aMad = (mad - 0.035f) / 0.035f;
                            float aDc = (maxDc - 0.010f) / 0.012f;
                            float t = Math.min(1f, Math.max(aMad, aDc));
                            subAtten[gi] = Math.max(0f, 1f - t);
                        } else {
                            subAtten[gi] = 1f;
                        }
                    }
                }
                // Smoothstep feather on left/top overlap, plus right/bottom feather when neighbor is skipped
                int left = x0 > 0 ? OVERLAP : 0;
                int top = y0 > 0 ? OVERLAP : 0;
                int right = (ix + 1 < nx && !active[iy][ix + 1]) ? OVERLAP : 0;
                int bottom = (iy + 1 < ny && !active[iy + 1][ix]) ? OVERLAP : 0;
                float tileStrength = tileStrengths[iy][ix];
                for (int y = 0; y < TILE; y++) {
                    int at = ((y0 + y) * w + x0) * ch;
                    original.position(at);
                    original.get(source);
                    px.position(at);
                    px.get(row);
                    float wy = 1f;
                    if (top > 0 && y < top) wy = Math.min(wy, smoothstep((y + 0.5f) / top));
                    if (bottom > 0 && y >= TILE - bottom) {
                        wy = Math.min(wy, smoothstep((TILE - y - 0.5f) / bottom));
                    }
                    float fy = (y + 0.5f) * (1f / SUB) - 0.5f;
                    if (fy < 0f) fy = 0f;
                    else if (fy > GRID - 1) fy = GRID - 1;
                    int gy0 = (int) fy;
                    int gy1 = Math.min(GRID - 1, gy0 + 1);
                    float ty = fy - gy0;
                    for (int x = 0; x < TILE; x++) {
                        float wx = 1f;
                        if (left > 0 && x < left) wx = Math.min(wx, smoothstep((x + 0.5f) / left));
                        if (right > 0 && x >= TILE - right) {
                            wx = Math.min(wx, smoothstep((TILE - x - 0.5f) / right));
                        }
                        float fx = (x + 0.5f) * (1f / SUB) - 0.5f;
                        if (fx < 0f) fx = 0f;
                        else if (fx > GRID - 1) fx = GRID - 1;
                        int gx0 = (int) fx;
                        int gx1 = Math.min(GRID - 1, gx0 + 1);
                        float tx = fx - gx0;
                        int i00 = gy0 * GRID + gx0;
                        int i10 = gy0 * GRID + gx1;
                        int i01 = gy1 * GRID + gx0;
                        int i11 = gy1 * GRID + gx1;
                        float w00 = (1f - tx) * (1f - ty);
                        float w10 = tx * (1f - ty);
                        float w01 = (1f - tx) * ty;
                        float w11 = tx * ty;
                        float curDcR = w00 * dcR[i00] + w10 * dcR[i10] + w01 * dcR[i01] + w11 * dcR[i11];
                        float curDcG = w00 * dcG[i00] + w10 * dcG[i10] + w01 * dcG[i01] + w11 * dcG[i11];
                        float curDcB = w00 * dcB[i00] + w10 * dcB[i10] + w01 * dcB[i01] + w11 * dcB[i11];
                        float curAtten = w00 * subAtten[i00] + w10 * subAtten[i10]
                                + w01 * subAtten[i01] + w11 * subAtten[i11];

                        float fade = wx * wy;
                        int p = y * TILE + x;
                        float sr = (source[ch * x] & 0xFF) * (1f / 255);
                        float sg = (source[ch * x + 1] & 0xFF) * (1f / 255);
                        float sb = (source[ch * x + 2] & 0xFF) * (1f / 255);
                        float orClean = out[p] - curDcR;
                        if (orClean < 0f) orClean = 0f;
                        else if (orClean > 1f) orClean = 1f;
                        float ogClean = out[plane + p] - curDcG;
                        if (ogClean < 0f) ogClean = 0f;
                        else if (ogClean > 1f) ogClean = 1f;
                        float obClean = out[2 * plane + p] - curDcB;
                        if (obClean < 0f) obClean = 0f;
                        else if (obClean > 1f) obClean = 1f;
                        float effStrength = tileStrength * curAtten;
                        float cr = sr + effStrength * (orClean - sr);
                        float cg = sg + effStrength * (ogClean - sg);
                        float cb = sb + effStrength * (obClean - sb);
                        // Protect sharp luma edges and dark ribbed fabric from FP16 luma/chroma hallucinations
                        float sy = 0.299f * sr + 0.587f * sg + 0.114f * sb;
                        float cy = 0.299f * cr + 0.587f * cg + 0.114f * cb;
                        float dl = cy - sy;
                        float maxLuma = Math.min(MAX_LUMA_DELTA, 0.16f * sy + 0.004f);
                        if (Math.abs(dl) > maxLuma) {
                            float clampedDl = Math.copySign(maxLuma, dl);
                            float corr = clampedDl - dl;
                            cr += corr;
                            cg += corr;
                            cb += corr;
                            cy = sy + clampedDl;
                        }
                        float maxChroma = Math.min(0.028f, 0.18f * sy + 0.004f);
                        float dcr = (cr - cy) - (sr - sy);
                        float dcg = (cg - cy) - (sg - sy);
                        float dcb = (cb - cy) - (sb - sy);
                        if (Math.abs(dcr) > maxChroma) {
                            cr = cy + (sr - sy) + Math.copySign(maxChroma, dcr);
                        }
                        if (Math.abs(dcg) > maxChroma) {
                            cg = cy + (sg - sy) + Math.copySign(maxChroma, dcg);
                        }
                        if (Math.abs(dcb) > maxChroma) {
                            cb = cy + (sb - sy) + Math.copySign(maxChroma, dcb);
                        }
                        float br = (row[ch * x] & 0xFF) * (1f / 255);
                        float bg = (row[ch * x + 1] & 0xFF) * (1f / 255);
                        float bb = (row[ch * x + 2] & 0xFF) * (1f / 255);
                        row[ch * x] = (byte) Math.max(0, Math.min(255, Math.round((br + fade * (cr - br)) * 255)));
                        row[ch * x + 1] = (byte) Math.max(0, Math.min(255, Math.round((bg + fade * (cg - bg)) * 255)));
                        row[ch * x + 2] = (byte) Math.max(0, Math.min(255, Math.round((bb + fade * (cb - bb)) * 255)));
                    }
                    px.position(at);
                    px.put(row);
                }
                tiles++;
            }
        }
        if (counts != null) {
            counts[0] = tiles;
            counts[1] = skipped;
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        Log.i(TAG, "NPU denoiser: " + tiles + " tiles (" + skipped + " clean, skipped) on "
                + backend + " in " + ms + " ms");
        return ms;
    }

    /**
     * Luma noise of a photo in 8-bit levels, per 16 px block: Immerkær's Laplacian estimate
     * (1996). Textured blocks read high, so a region's noise is a low quantile of its blocks.
     * Blocks that are black or clipped hold no noise to measure and are left out.
     */
    static final class NoiseGrid {
        static final int B = 16;
        final int cols, rows;
        final float[] sigma;

        private NoiseGrid(int cols, int rows, float[] sigma) {
            this.cols = cols;
            this.rows = rows;
            this.sigma = sigma;
        }

        static NoiseGrid measure(ByteBuffer pixels, int w, int h, int ch) {
            int cols = w / B, rows = h / B;
            float[] sigma = new float[cols * rows];
            ByteBuffer px = pixels.duplicate();
            byte[] band = new byte[w * B * ch];
            int[] luma = new int[w * B];
            final int n = (B - 2) * (B - 2);
            final double scale = Math.sqrt(Math.PI / 2) / (6.0 * 8 * n);
            for (int r = 0; r < rows; r++) {
                px.position(r * B * w * ch);
                px.get(band);
                for (int i = 0; i < w * B; i++) {
                    int o = i * ch;
                    // 8 x luma (Rec. 601 weights, near enough for noise)
                    luma[i] = 2 * (band[o] & 0xFF) + 5 * (band[o + 1] & 0xFF) + (band[o + 2] & 0xFF);
                }
                for (int c = 0; c < cols; c++) {
                    long sum = 0, level = 0;
                    int x0 = c * B;
                    for (int y = 1; y < B - 1; y++) {
                        int up = (y - 1) * w, mid = y * w, down = (y + 1) * w;
                        for (int x = x0 + 1; x < x0 + B - 1; x++) {
                            int v = luma[up + x - 1] - 2 * luma[up + x] + luma[up + x + 1]
                                    - 2 * luma[mid + x - 1] + 4 * luma[mid + x] - 2 * luma[mid + x + 1]
                                    + luma[down + x - 1] - 2 * luma[down + x] + luma[down + x + 1];
                            sum += Math.abs(v);
                            level += luma[mid + x];
                        }
                    }
                    float mean = level / (8f * n);
                    sigma[r * cols + c] = mean < 8 || mean > 245 ? -1 : (float) (sum * scale);
                }
            }
            return new NoiseGrid(cols, rows, sigma);
        }

        /** The quantile of the region's blocks, or -1 when none is measurable */
        float noise(int x, int y, int width, int height, float quantile) {
            int bx0 = x / B, by0 = y / B;
            int bx1 = Math.min(cols, (x + width) / B), by1 = Math.min(rows, (y + height) / B);
            float[] values = new float[Math.max(0, (bx1 - bx0) * (by1 - by0))];
            int count = 0;
            for (int by = by0; by < by1; by++) {
                for (int bx = bx0; bx < bx1; bx++) {
                    float s = sigma[by * cols + bx];
                    if (s >= 0) values[count++] = s;
                }
            }
            if (count == 0) return -1;
            java.util.Arrays.sort(values, 0, count);
            return values[Math.min(count - 1, (int) (quantile * count))];
        }
    }

    private MappedByteBuffer map(String asset) throws IOException {
        // Packed without compression (app/build.gradle.kts), so the asset can be mapped
        try (AssetFileDescriptor fd = context.getAssets().openFd(asset);
             FileInputStream stream = new FileInputStream(fd.getFileDescriptor());
             FileChannel channel = stream.getChannel()) {
            return channel.map(FileChannel.MapMode.READ_ONLY, fd.getStartOffset(), fd.getDeclaredLength());
        }
    }

    private static ByteBuffer floatBuffer(int floats) {
        return ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder());
    }
}
