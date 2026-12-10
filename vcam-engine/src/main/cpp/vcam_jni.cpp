// JNI bridge between com.vcam.engine.VcamEngine and the Rust core.

#include <android/bitmap.h>
#include <jni.h>

#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <iomanip>
#include <new>
#include <sstream>
#include <string>
#include <vector>

#include "device_info.h"
#include "plus/engine.h"
#include "plus/synthetic.h"
#include "vcam_core.h"

namespace {

std::string selfTestReport() {
    VcamSelfTestReport report{};
    const auto started = std::chrono::steady_clock::now();
    if (vcam_core_self_test(&report) != 0) return "Self test could not run";
    const double totalMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - started).count();

    const bool merged = report.merged_psnr > report.single_psnr + 3.0;
    const bool developed = report.pipeline_ok != 0;
    const bool balanced = std::isfinite(report.white_balance_error) &&
                          report.white_balance_error < 10.0;

    std::ostringstream out;
    out << std::fixed << std::setprecision(1);
    out << "Vcam Engine core " << vcam_core_version() << "\n";
    out << "CPU: " << vcam::describeCpu() << ", " << report.threads << " threads used\n\n";
    out << "Burst: " << report.frames << " frames of " << report.width << "x" << report.height
        << "\n";
    out << "Noise: one frame " << report.single_psnr << " dB, merged " << report.merged_psnr
        << " dB\n";
    out << "Align and merge: " << report.merge_ms << " ms\n";
    out << "Full pipeline: " << report.pipeline_ms << " ms\n";
    out << "White balance error: " << report.white_balance_error << " %\n";
    out << "Total: " << totalMs << " ms\n\n";
    out << "Merge: " << (merged ? "OK" : "failed") << "\n";
    out << "White balance: " << (balanced ? "OK" : "failed") << "\n";
    out << "Pipeline: " << (developed ? "OK" : "failed") << "\n\n";
    out << vcamplus::selfTest();
    return out.str();
}

void throwState(JNIEnv *env, const std::string &message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr) env->ThrowNew(type, message.c_str());
}

// Index of each value in VcamEngine.Burst's int and float arrays
enum Ints {
    kWidth, kHeight, kCfa, kOwnWhiteBalance, kShadingColumns, kShadingRows, kFullWidth,
    kFullHeight, kCropX, kCropY, kRotation, kMirror, kStyle, kPlus, kIntCount
};
enum Floats {
    kBlack = 0, kWhite = 4, kNoiseScale, kNoiseOffset, kNeutral, kMatrix = kNeutral + 3,
    kFloatCount = kMatrix + 9
};

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_vcam_engine_VcamEngine_nativeVersion(JNIEnv *env, jclass) {
    return env->NewStringUTF(vcam_core_version());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_vcam_engine_VcamEngine_nativeSelfTest(JNIEnv *env, jclass) {
    return env->NewStringUTF(selfTestReport().c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_vcam_engine_VcamEngine_nativeCopyFrame(JNIEnv *env, jclass, jobject plane, jint rowStride,
                                                jint x, jint y, jint width, jint height) {
    auto *base = static_cast<uint8_t *>(env->GetDirectBufferAddress(plane));
    const jlong capacity = env->GetDirectBufferCapacity(plane);
    if (base == nullptr || x < 0 || y < 0 || width <= 0 || height <= 0) {
        throwState(env, "Not a RAW plane");
        return 0;
    }
    const size_t rowBytes = static_cast<size_t>(width) * 2;
    const size_t last = static_cast<size_t>(y + height - 1) * rowStride + x * 2 + rowBytes;
    if (rowStride < static_cast<jint>(rowBytes) || last > static_cast<size_t>(capacity)) {
        throwState(env, "The crop lies outside the RAW plane");
        return 0;
    }
    auto *frame = static_cast<uint8_t *>(std::malloc(rowBytes * height));
    if (frame == nullptr) {
        throwState(env, "No memory for a RAW frame");
        return 0;
    }
    for (jint row = 0; row < height; row++) {
        std::memcpy(frame + row * rowBytes,
                    base + static_cast<size_t>(y + row) * rowStride + x * 2, rowBytes);
    }
    return reinterpret_cast<jlong>(frame);
}

extern "C" JNIEXPORT void JNICALL
Java_com_vcam_engine_VcamEngine_nativeFreeFrame(JNIEnv *, jclass, jlong frame) {
    std::free(reinterpret_cast<void *>(frame));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_vcam_engine_VcamEngine_nativeProcess(JNIEnv *env, jclass, jlongArray frames,
                                              jintArray ints, jfloatArray floats,
                                              jfloatArray shading, jintArray viewfinder,
                                              jobject bitmap) {
    const jsize count = env->GetArrayLength(frames);
    std::vector<jlong> handles(count);
    env->GetLongArrayRegion(frames, 0, count, handles.data());
    std::vector<const uint16_t *> pointers(count);
    for (jsize k = 0; k < count; k++) {
        pointers[k] = reinterpret_cast<const uint16_t *>(handles[k]);
    }
    // The frames are ours now: gone after the merge, or when this returns early
    struct FrameOwner {
        std::vector<const uint16_t *> &pointers;
        void release() {
            for (auto &p : pointers) {
                std::free(const_cast<uint16_t *>(p));
                p = nullptr;
            }
        }
        ~FrameOwner() { release(); }
    } owner{pointers};
    if (env->GetArrayLength(ints) != kIntCount || env->GetArrayLength(floats) != kFloatCount) {
        throwState(env, "Wrong parameter count");
        return nullptr;
    }
    std::vector<jint> i(kIntCount);
    std::vector<jfloat> f(kFloatCount);
    env->GetIntArrayRegion(ints, 0, kIntCount, i.data());
    env->GetFloatArrayRegion(floats, 0, kFloatCount, f.data());


    std::vector<jfloat> gains;
    if (shading != nullptr) {
        const jsize length = env->GetArrayLength(shading);
        if (length < static_cast<jsize>(i[kShadingColumns]) * i[kShadingRows] * 4) {
            throwState(env, "Short lens shading map");
            return nullptr;
        }
        gains.resize(length);
        env->GetFloatArrayRegion(shading, 0, length, gains.data());
    }

    VcamParams params{};
    params.width = i[kWidth];
    params.height = i[kHeight];
    params.cfa = i[kCfa];
    std::memcpy(params.black, &f[kBlack], sizeof(params.black));
    params.white = f[kWhite];
    params.noise_scale = f[kNoiseScale];
    params.noise_offset = f[kNoiseOffset];
    std::memcpy(params.camera_neutral, &f[kNeutral], sizeof(params.camera_neutral));
    params.own_white_balance = i[kOwnWhiteBalance];
    std::memcpy(params.color_matrix, &f[kMatrix], sizeof(params.color_matrix));
    params.shading = gains.empty() ? nullptr : gains.data();
    params.shading_columns = i[kShadingColumns];
    params.shading_rows = i[kShadingRows];
    params.full_width = i[kFullWidth];
    params.full_height = i[kFullHeight];
    params.crop_x = i[kCropX];
    params.crop_y = i[kCropY];
    params.rotation = i[kRotation];
    params.mirror = i[kMirror];
    params.style = i[kStyle];

    // Only VCam Engine+ follows the viewfinder
    std::vector<jint> seen;
    if (viewfinder != nullptr && i[kPlus] != 0) {
        seen.resize(env->GetArrayLength(viewfinder));
        env->GetIntArrayRegion(viewfinder, 0, static_cast<jsize>(seen.size()), seen.data());
    }

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        throwState(env, "The output must be an ARGB_8888 bitmap");
        return nullptr;
    }
    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        throwState(env, "Unable to lock the output bitmap");
        return nullptr;
    }
    VcamReport report{};
    const bool rotated = params.rotation % 180 == 90;
    const uint32_t outWidth = rotated ? params.height : params.width;
    const uint32_t outHeight = rotated ? params.width : params.height;
    int32_t result = -1;
    const bool fits = info.width == outWidth && info.height == outHeight;
    if (fits && i[kPlus] != 0) {
        try {
            vcamplus::Merged merged;
            const bool done = vcamplus::merge(params, pointers.data(), count, merged);
            owner.release();
            const vcamplus::Look look{seen.data(), static_cast<int>(seen.size())};
            if (done && vcamplus::finish(params, merged, static_cast<uint8_t *>(pixels),
                                         info.stride, report, look)) {
                result = 0;
            }
        } catch (const std::bad_alloc &) {
            result = -3;
        }
    } else if (fits) {
        VcamMerged *merged = nullptr;
        result = vcam_merge(&params, pointers.data(), count, &merged);
        // Hundreds of megabytes the rest of the pipeline can use
        owner.release();
        if (result == 0) {
            result = vcam_develop(&params, merged, static_cast<uint8_t *>(pixels), info.stride,
                                  &report);
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    if (result != 0) {
        throwState(env, result == -2   ? "Vcam Engine supports Bayer sensors only"
                        : result == -3 ? "Not enough memory for the burst"
                                       : "Vcam Engine rejected the burst");
        return nullptr;
    }

    std::ostringstream out;
    out << std::fixed << std::setprecision(3) << report.frames << " frames, reference "
        << report.reference << ", neutral " << report.neutral[0] << "/" << report.neutral[1]
        << "/" << report.neutral[2] << std::setprecision(2) << ", exposure "
        << report.exposure_stops << " EV, merge " << std::setprecision(0) << report.merge_ms
        << " ms, develop " << report.develop_ms << " ms";
    if (!seen.empty()) out << ", viewfinder " << seen.size() << " px";
    return env->NewStringUTF(out.str().c_str());
}
