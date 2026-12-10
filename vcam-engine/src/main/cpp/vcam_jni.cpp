// JNI bridge between com.vcam.engine.VcamEngine and the Rust core.

#include <jni.h>

#include <chrono>
#include <cmath>
#include <iomanip>
#include <sstream>
#include <string>

#include "device_info.h"
#include "vcam_core.h"

namespace {

std::string selfTestReport() {
    VcamSelfTestReport report{};
    const auto started = std::chrono::steady_clock::now();
    if (vcam_core_self_test(&report) != 0) return "Self test could not run";
    const double totalMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - started).count();

    const bool merged = report.merged_psnr > report.single_psnr + 3.0;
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
    out << "Demosaic: " << report.demosaic_ms << " ms\n";
    out << "White balance error: " << report.white_balance_error << " %\n";
    out << "Total: " << totalMs << " ms\n\n";
    out << "Merge: " << (merged ? "OK" : "failed") << "\n";
    out << "White balance: " << (balanced ? "OK" : "failed");
    return out.str();
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_vcam_engine_VcamEngine_nativeVersion(JNIEnv *env, jclass) {
    return env->NewStringUTF(vcam_core_version());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_vcam_engine_VcamEngine_nativeSelfTest(JNIEnv *env, jclass) {
    return env->NewStringUTF(selfTestReport().c_str());
}
