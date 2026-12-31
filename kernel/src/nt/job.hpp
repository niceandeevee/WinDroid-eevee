#pragma once
#include "../nt.hpp"

namespace pn {

// JOBOBJECT_CPU_RATE_CONTROL_INFORMATION, flags and then the rate: what Windows gives the app in front, or one that works for it: 90 %
// of the processors (SoftCapHigh, of the policies below SYSTEM\ResourcePolicyStore). The next moment it is 1 % or a weight, and then
// the app is suspended.
constexpr u32 kCpuRateEnabled = 1;
constexpr u64 kCpuRateInFront = 9000ull << 32 | kCpuRateEnabled;

}  // namespace pn
