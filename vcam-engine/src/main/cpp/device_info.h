// What the engine can count on from this CPU.
#pragma once

#include <string>

namespace vcam {

// ABI, core count and the SIMD extensions the kernel reports.
std::string describeCpu();

}  // namespace vcam
