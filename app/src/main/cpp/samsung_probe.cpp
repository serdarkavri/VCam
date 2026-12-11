// JNI entry point of app.grapheneos.camera.util.SamsungLibProbe (ROADMAP 13.1).
//
// Samsung's camera processing libraries are public native libraries on Galaxy phones
// (/system/etc/public.libraries-camera.samsung.txt, /vendor/etc/public.libraries.txt), so an app
// that requests them with <uses-native-library> may load them. The probe answers whether Vcam
// really can: it loads one library, reads its version and builds and frees one engine object
// through the library's no-argument factory. Nothing is processed.
#include <jni.h>

#include <android/log.h>
#include <dlfcn.h>

#include <string>

#define LOG_TAG "SamsungProbe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

using Factory = void* (*)();
using Destroy = void (*)(void*);
using VersionName = const char* (*)();
using VersionCode = int (*)();

std::string utf(JNIEnv* env, jstring s) {
    if (s == nullptr) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars != nullptr ? chars : "");
    if (chars != nullptr) env->ReleaseStringUTFChars(s, chars);
    return out;
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_app_grapheneos_camera_util_SamsungLibProbe_probe(
        JNIEnv* env, jclass, jstring jLib, jstring jFactory, jstring jDestroy) {
    const std::string lib = utf(env, jLib);
    const std::string factory = utf(env, jFactory);
    const std::string destroy = utf(env, jDestroy);
    std::string out = lib + ": ";

    // Logged before every step: if a library aborts the process, logcat shows the last one.
    LOGI("%s: dlopen", lib.c_str());
    void* handle = dlopen(lib.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (handle == nullptr) {
        const char* error = dlerror();
        out += "not loaded (";
        out += std::string(error != nullptr ? error : "no error text").substr(0, 240);
        out += ")";
        LOGI("%s", out.c_str());
        return env->NewStringUTF(out.c_str());
    }
    out += "loaded";

    if (auto name = reinterpret_cast<VersionName>(dlsym(handle, "getVersionName"))) {
        const char* version = name();
        out += ", version ";
        out += version != nullptr ? version : "?";
    }
    if (auto code = reinterpret_cast<VersionCode>(dlsym(handle, "getVersionCode"))) {
        out += " (" + std::to_string(code()) + ")";
    }

    auto make = reinterpret_cast<Factory>(dlsym(handle, factory.c_str()));
    if (make == nullptr) {
        out += ", no " + factory;
    } else {
        LOGI("%s: %s", lib.c_str(), factory.c_str());
        void* engine = make();
        out += engine != nullptr ? ", engine built" : ", factory returned null";
        auto release = destroy.empty()
                ? nullptr : reinterpret_cast<Destroy>(dlsym(handle, destroy.c_str()));
        if (engine != nullptr && release != nullptr) {
            LOGI("%s: %s", lib.c_str(), destroy.c_str());
            release(engine);
            out += " and freed";
        }
    }
    // The library stays loaded: unloading code that may have started threads is unsafe, and
    // the dynamic linker keeps it for the next press anyway.
    LOGI("%s", out.c_str());
    return env->NewStringUTF(out.c_str());
}

}  // extern "C"
