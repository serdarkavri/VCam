#include "device_info.h"

#include <sstream>
#include <thread>

#if defined(__aarch64__) || defined(__arm__)
#include <sys/auxv.h>
#endif

namespace vcam {

namespace {

#if defined(__aarch64__)
constexpr const char *kAbi = "arm64-v8a";
#elif defined(__arm__)
constexpr const char *kAbi = "armeabi-v7a";
#elif defined(__x86_64__)
constexpr const char *kAbi = "x86_64";
#elif defined(__i386__)
constexpr const char *kAbi = "x86";
#else
constexpr const char *kAbi = "unknown";
#endif

}  // namespace

std::string describeCpu() {
    std::ostringstream out;
    out << kAbi << ", " << std::thread::hardware_concurrency() << " cores";
#if defined(__aarch64__)
    // Bits of AT_HWCAP on arm64 (asm/hwcap.h)
    const unsigned long caps = getauxval(AT_HWCAP);
    out << ", NEON" << ((caps & (1UL << 9)) ? ", fp16" : "")
        << ((caps & (1UL << 20)) ? ", dotprod" : "") << ((caps & (1UL << 22)) ? ", SVE" : "");
#elif defined(__arm__)
    const unsigned long caps = getauxval(AT_HWCAP);
    out << ((caps & (1UL << 12)) ? ", NEON" : ", no NEON");
#endif
    return out.str();
}

}  // namespace vcam
