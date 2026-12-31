#include "store.hpp"

#include <algorithm>
#include <thread>

#include "../log.hpp"
#include "../thread.hpp"
#include "../win32k/host.hpp"
#include "job.hpp"

namespace pn {

namespace {

bool is_store(const ke::Cell* p) {
    static constexpr std::u16string_view kFolder = u"\\microsoft.windowsstore_";
    const std::u16string_view path(p->nt_path.data(), p->nt_path.size());
    return !p->end_by && !p->ended &&
           std::search(path.begin(), path.end(), kFolder.begin(), kFolder.end(),
                       [](char16_t a, char16_t b) { return (a >= u'A' && a <= u'Z' ? a + 32 : a) == b; }) != path.end();
}

}  // namespace

// An app that was only suspended comes back without a new process, and a process of the Store may be for a task that nobody sees. So
// what counts is the share of the processor that Windows gives the app in front.
bool store_comes(ke::Job* job) {
    if (job->cpu_rate != kCpuRateInFront) return job->store = false;
    if (job->store) return false;
    for (const ke::Cell* p : ke::processes())
        if (is_store(p) && ke::in_job(p, job)) return job->store = true;
    return false;
}

// Not on the thread of the caller: that is the one that brings the app to the front, and the app may take a moment to listen.
void store_opened() {
    PN_INFO("[store] the user opens the Store");
    std::thread([] {
        block_signals();
        win32k::tell_display("store");
    }).detach();
}

}  // namespace pn
