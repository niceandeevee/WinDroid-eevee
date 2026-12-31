// Debugging aids that work on the program's code. See debug.cpp.
#pragma once
#include <ucontext.h>
#include <unistd.h>

#include <string>

#include "nt.hpp"

namespace pn {

void debug_image_mapped(const std::string& path, u64 base);
bool debug_breakpoint(ucontext_t* uc);  // true if it was one of ours, and handled
std::string place_of(u64 at);  // " kernelbase.dll+1234", or the address alone
// Notes a line about an exception and logs it. log_exceptions() writes the last ones again: behind the long list of calls that a
// program leaves when it dies, where whoever looks at the end of the log finds them.
void log_exception(const std::string& line);
void log_exceptions();
std::string callers_of(const ucontext_t& uc, int most = 8);  // of a system call, for the log: " kernelbase.dll+1234 ...", the nearest first
std::string callers_at(u64 lr, u64 fp, int most = 8);        // the same from these two registers
// What is behind 0xC000027B, by which programs with a XAML or WinRT error end: the errors that were set aside, each with where it began. Empty if
// there are none between `sp` and 64 KB above it, where RaiseFailFastException's caller has them; `narrow`: of a 32-bit program.
std::string stowed_errors(u64 sp, bool narrow);

}  // namespace pn
