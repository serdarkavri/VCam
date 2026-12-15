#include <jni.h>
#include <cstdint>

extern "C" {
const char* vcam_render_version();
int32_t vcam_render_fp16_bayer(
    const uint16_t* raw_f16,
    int32_t width,
    int32_t height,
    int32_t cfa,
    int32_t rotation,
    int32_t mirror,
    const float* white_point,
    const float* gain_map,
    int32_t map_w,
    int32_t map_h,
    const float* sensor_to_prophoto,
    const float* display_matrix,
    uint8_t* out_rgba);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_vcam_render_RustRenderer_nativeVersion(JNIEnv* env, jclass) {
    return env->NewStringUTF(vcam_render_version());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_vcam_render_RustRenderer_nativeRenderFp16Bayer(
    JNIEnv* env,
    jclass,
    jobject rawF16,
    jint width,
    jint height,
    jint cfa,
    jint rotation,
    jboolean mirror,
    jfloatArray whitePoint,
    jfloatArray gainMap,
    jint mapW,
    jint mapH,
    jfloatArray sensorToProPhoto,
    jfloatArray displayMatrix,
    jobject outRgba) {

    if (!rawF16 || !outRgba || !whitePoint || !sensorToProPhoto || !displayMatrix) {
        return -1;
    }

    auto* rawPtr = static_cast<const uint16_t*>(env->GetDirectBufferAddress(rawF16));
    auto* outPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(outRgba));
    if (!rawPtr || !outPtr) {
        return -2;
    }

    jlong rawCap = env->GetDirectBufferCapacity(rawF16);
    jlong outCap = env->GetDirectBufferCapacity(outRgba);
    jlong pixels = static_cast<jlong>(width) * static_cast<jlong>(height);
    if (width < 4 || height < 4 || rawCap < pixels * 2 || outCap < pixels * 4) {
        return -3;
    }

    if (env->GetArrayLength(whitePoint) < 3 ||
        env->GetArrayLength(sensorToProPhoto) < 9 ||
        env->GetArrayLength(displayMatrix) < 9) {
        return -4;
    }

    jfloat* wp = env->GetFloatArrayElements(whitePoint, nullptr);
    jfloat* s2p = env->GetFloatArrayElements(sensorToProPhoto, nullptr);
    jfloat* dm = env->GetFloatArrayElements(displayMatrix, nullptr);
    jfloat* gm = nullptr;
    if (gainMap != nullptr && mapW > 0 && mapH > 0 &&
        env->GetArrayLength(gainMap) >= mapW * mapH * 4) {
        gm = env->GetFloatArrayElements(gainMap, nullptr);
    }

    int32_t rc = vcam_render_fp16_bayer(
        rawPtr,
        width,
        height,
        cfa,
        rotation,
        mirror ? 1 : 0,
        wp,
        gm,
        gm ? mapW : 0,
        gm ? mapH : 0,
        s2p,
        dm,
        outPtr);

    if (gm) env->ReleaseFloatArrayElements(gainMap, gm, JNI_ABORT);
    env->ReleaseFloatArrayElements(displayMatrix, dm, JNI_ABORT);
    env->ReleaseFloatArrayElements(sensorToProPhoto, s2p, JNI_ABORT);
    env->ReleaseFloatArrayElements(whitePoint, wp, JNI_ABORT);

    return rc;
}
