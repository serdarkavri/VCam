// JNI entry points of app.grapheneos.camera.capturer.VStackNative. All calls for one handle
// come from the same thread (ViewfinderStacker's executor).
#include <jni.h>

#include <android/log.h>

#include <chrono>
#include <cstdint>

#include "vstack.h"

#define LOG_TAG "ViewfinderStack"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Reads a direct buffer of the image in place. The last row of a plane may stop short of its
// row stride, so only the bytes really addressed have to be there.
bool planeOf(JNIEnv* env, jobject buffer, jint rowStride, jint pixelStride, int w, int h,
             vstack::Plane& out) {
    if (buffer == nullptr || rowStride <= 0 || pixelStride <= 0) return false;
    auto* data = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (data == nullptr || capacity <= 0) return false;
    const int64_t needed = int64_t(h - 1) * rowStride + int64_t(w - 1) * pixelStride + 1;
    if (needed > capacity) return false;
    out = {data, rowStride, pixelStride};
    return true;
}

double millisSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start)
        .count();
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_app_grapheneos_camera_capturer_VStackNative_create(JNIEnv*, jclass, jint width,
                                                        jint height, jint threshold) {
    if (width < 32 || height < 32) return 0;
    try {
        return reinterpret_cast<jlong>(new vstack::Stacker(width, height, threshold));
    } catch (...) {
        LOGE("no memory for a %dx%d stack", width, height);
        return 0;
    }
}

// Returns the merged share of the frame in per mille, or -1 if the frame cannot be read
JNIEXPORT jint JNICALL
Java_app_grapheneos_camera_capturer_VStackNative_add(
        JNIEnv* env, jclass, jlong handle,
        jobject y, jint yRowStride, jint yPixelStride,
        jobject u, jint uRowStride, jint uPixelStride,
        jobject v, jint vRowStride, jint vPixelStride) {
    auto* stacker = reinterpret_cast<vstack::Stacker*>(handle);
    if (stacker == nullptr) return -1;
    const int w = stacker->width(), h = stacker->height();
    vstack::Plane py{}, pu{}, pv{};
    if (!planeOf(env, y, yRowStride, yPixelStride, w, h, py) ||
        !planeOf(env, u, uRowStride, uPixelStride, w / 2, h / 2, pu) ||
        !planeOf(env, v, vRowStride, vPixelStride, w / 2, h / 2, pv)) {
        LOGE("unreadable planes: y %d/%d, u %d/%d, v %d/%d", yRowStride, yPixelStride,
             uRowStride, uPixelStride, vRowStride, vPixelStride);
        return -1;
    }
    const auto start = std::chrono::steady_clock::now();
    vstack::FrameReport report{};
    if (!stacker->add(py, pu, pv, report)) {
        LOGE("frame refused: luma pixel stride %d", yPixelStride);
        return -1;
    }
    LOGI("frame %d: shift %d,%d, merged %.1f%%, %.1f ms", stacker->frames() - 1, report.dx,
         report.dy, report.merged * 100.f, millisSince(start));
    return static_cast<jint>(report.merged * 1000.f + 0.5f);
}

JNIEXPORT jboolean JNICALL
Java_app_grapheneos_camera_capturer_VStackNative_finishNv21(JNIEnv* env, jclass, jlong handle,
                                                            jint rotation, jboolean mirror,
                                                            jbyteArray out) {
    auto* stacker = reinterpret_cast<vstack::Stacker*>(handle);
    if (stacker == nullptr || out == nullptr) return JNI_FALSE;
    const int64_t needed = int64_t(stacker->width()) * stacker->height() * 3 / 2;
    if (env->GetArrayLength(out) < needed) return JNI_FALSE;

    const auto start = std::chrono::steady_clock::now();
    auto* bytes = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(out, nullptr));
    if (bytes == nullptr) return JNI_FALSE;
    const bool ok = stacker->finishNv21(bytes, rotation, mirror == JNI_TRUE);
    env->ReleasePrimitiveArrayCritical(out, bytes, 0);
    LOGI("NV21 rotation %d, mirror %d: %.1f ms", rotation, mirror == JNI_TRUE, millisSince(start));
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_app_grapheneos_camera_capturer_VStackNative_release(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<vstack::Stacker*>(handle);
}

}  // extern "C"
