// Between the GPU driver in a Windows process (driver/umd) and the process that has Vulkan
// (driver/gpu): starts that one, maps the memory they share, and lets them wait for each other.
//
// Android may end the Vulkan process at any time, and a phone's GPU may lack something. A program that loses its Vulkan
// process gets "device removed" from the driver, as on Windows after a driver's fault, and makes a new device. That one
// has a new Vulkan process, or WARP after the second loss in a session. The first program that asks finds out whether
// the GPU is fit at all: then WARP is named to all from the start (NtGdiDdDDIQueryAdapterInfo).
#include "gpu.hpp"

#include <fcntl.h>
#include <linux/futex.h>
#include <linux/memfd.h>
#include <poll.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <csignal>
#include <ctime>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "../log.hpp"
#include "../spawn.hpp"
#include "../vm.hpp"
#include "../wow/wow.hpp"
#include "session.hpp"

namespace pn::win32k {

using namespace ::gpu;

namespace {

constexpr u32 kLosses = 2;  // so many in a session, and the GPU is left alone

struct Session {  // for all programs
    std::atomic<u32> losses{0};
    std::atomic<bool> unfit{false};
    std::atomic<bool> verified{false};
    std::atomic<bool> use_copy{false};
    char why[200] = {};  // unfit
    std::atomic<bool> apps_unfit{false};  // for all programs but Start, which may do without more
};
Session& session() { return shared_state<Session>(SLOT_GPU); }

// From now on WARP draws in this session. Not in Start if another program could not begin: that one has to have all of
// Direct3D 11.0, and Start finds out for itself.
void give_up(const std::string& why, bool at_start = false) {
    Session& s = session();
    if (at_start && !is_start()) {
        if (!s.unfit && !s.apps_unfit.exchange(true)) logf("[gpu] the phone's GPU does not draw apps in this session: %s", why.c_str());
        return;
    }
    if (s.unfit) return;
    std::snprintf(s.why, sizeof s.why, "%s", why.c_str());
    if (!s.unfit.exchange(true)) logf("[gpu] the phone's GPU is not used any more in this session: %s", why.c_str());
}

struct Link {  // to one Vulkan process
    int sock = -1, pid = -1;
    Header* header = nullptr;
    u64 base = 0;
    std::vector<u64> arenas;
    bool counted = false;  // among the losses
    ~Link() {
        pollfd p{sock, 0, 0};
        const bool there = pid > 0 && poll(&p, 1, 0) == 0;
        ::close(sock);  // which ends that process,
        if (there && header && header->lost) kill(pid, SIGKILL);  // unless it hangs
        for (u64 at : arenas) AddressSpace::get().unmap_view(at);
        if (base) AddressSpace::get().unmap_view(base);
    }
    // Whether it is still there. Its socket is closed when it has ended, however it did.
    bool alive() {
        pollfd p{sock, 0, 0};
        if (!header->lost && poll(&p, 1, 0) > 0 && (p.revents & (POLLHUP | POLLERR))) header->lost = 1;
        if (header->lost && !std::exchange(counted, true)) {
            const std::string why(header->why, strnlen(header->why, sizeof header->why));
            // The program has asked for something this GPU lacks (unfit() in driver/gpu/server.cpp): it would again.
            if (why.starts_with("it needs ")) give_up(why);
            else logf("[gpu] the Vulkan process has ended: loss %u of this session", ++session().losses);
        }
        return !header->lost;
    }
};
std::mutex g_mu;
std::map<u32, std::shared_ptr<Link>> g_links;
u32 g_last = 0;
std::shared_ptr<Link> g_first;  // made to find out whether the GPU is fit; the first driver that connects takes it

std::shared_ptr<Link> find_link(u32 n) {
    std::lock_guard lk(g_mu);
    auto it = g_links.find(n);
    return it == g_links.end() ? nullptr : it->second;
}

// Waits while *word is `seen`, for some milliseconds. False when the time is up.
bool wait_word(volatile u32* word, u32 seen, u32 ms) {
    timespec until;
    clock_gettime(CLOCK_MONOTONIC, &until);
    until.tv_sec += ms / 1000;
    until.tv_nsec += long(ms % 1000) * 1000000;
    if (until.tv_nsec >= 1000000000) until.tv_nsec -= 1000000000, ++until.tv_sec;
    while (*word == seen) {
        long r = syscall(SYS_futex, word, FUTEX_WAIT_BITSET, seen, &until, nullptr, FUTEX_BITSET_MATCH_ANY);
        if (r < 0 && errno == ETIMEDOUT) return *word != seen;
    }
    return true;
}

// Starts a Vulkan process and waits until it has tested itself. Null: it cannot be used, and `why` says for what reason.
std::shared_ptr<Link> start(std::string& why) {
    why = "the Vulkan process cannot be started";
    int mem = static_cast<int>(syscall(SYS_memfd_create, "pntgpu", MFD_CLOEXEC));
    if (mem < 0) return nullptr;
    auto l = std::make_shared<Link>();
    int sv[2] = {-1, -1}, pid = -1;
    if (ftruncate(mem, kHeader + kRingSize) == 0 &&
        nt_success(AddressSpace::get().map_view(l->base, kHeader + kRingSize, MEM_MAPPED, PAGE_READWRITE, mem, 0, true, nullptr,
                                                wow::active() ? wow::kZeroBits : 0)) &&
        socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) == 0) {
        l->header = reinterpret_cast<Header*>(l->base);
        l->header->exempt = is_start();
        if (session().verified.load(std::memory_order_acquire)) {
            l->header->skip_self_test = 1;
            l->header->use_copy = session().use_copy.load(std::memory_order_acquire) ? 1 : 0;
        }
        if (const char* n = std::getenv("POCKETNT_GPU_FAIL")) l->header->fail_shader = static_cast<u32>(std::atoi(n));
        pid = spawn_gpu({sv[1], mem, log_fd()});
        ::close(sv[1]);
        l->sock = sv[0];
    }
    ::close(mem);
    if (pid < 0) return nullptr;
    l->pid = pid;
    bool ended = false;
    for (int i = 0; i < 100 && !l->header->ready; ++i) {  // 5 s
        if (wait_word(&l->header->ready, 0, 50)) break;
        pollfd p{l->sock, 0, 0};
        if (poll(&p, 1, 0) > 0 && (p.revents & (POLLHUP | POLLERR))) {
            ended = true;  // it has crashed
            break;
        }
    }
    if (!l->header->ready || l->header->lost) {
        why = l->header->why[0] ? std::string(l->header->why, strnlen(l->header->why, sizeof l->header->why))
              : ended           ? "the Vulkan process crashes when it starts"
                                : "the Vulkan process does not answer";
        l->header->lost = 1;  // so that it is killed if it hangs
        return nullptr;
    }
    session().use_copy.store(l->header->use_copy != 0, std::memory_order_release);
    session().verified.store(true, std::memory_order_release);
    PN_INFO("[gpu] started, process %d", pid);
    return l;
}

NTSTATUS connect(Escape& e) {
    std::lock_guard lk(g_mu);
    auto l = std::exchange(g_first, nullptr);
    std::string why;
    if (!l || !l->alive()) l = start(why);
    if (!l) return give_up(why, true), st::UNSUCCESSFUL;
    if (is_start()) {
        logf("[start] drawn by GPU %.*s", static_cast<int>(sizeof l->header->name), l->header->name);
    } else {
        const std::string app = narrow(process().image_path.substr(process().image_path.find_last_of(u'\\') + 1));
        logf("[gpu] %s (%s) drawn by GPU %.*s", app.c_str(), wow::active() ? "32-bit" : "64-bit",
             static_cast<int>(sizeof l->header->name), l->header->name);
    }
    g_links[++g_last] = l;
    e.link = g_last;
    e.p = l->base;
    return st::SUCCESS;
}

NTSTATUS add_arena(Link& l, Escape& e) {
    std::lock_guard lk(g_mu);
    ArenaRequest q{e.a, 0, e.p};
    if (send(l.sock, &q, sizeof q, MSG_NOSIGNAL) != sizeof q) return l.alive(), st::UNSUCCESSFUL;
    u32 number = 0;
    std::vector<int> fds;
    if (recv_fds(l.sock, &number, sizeof number, fds) != sizeof number || !number || fds.size() != 1) return l.alive(), st::NO_MEMORY;
    u64 base = 0;
    NTSTATUS s = AddressSpace::get().map_view(base, q.size, MEM_MAPPED, PAGE_READWRITE, fds[0], 0, true, nullptr,
                                              wow::active() ? wow::kZeroBits : 0);
    ::close(fds[0]);
    if (!nt_success(s)) return s;
    l.arenas.push_back(base);
    PN_INFO("[gpu] arena %u: %llu MB at %llx", number, static_cast<unsigned long long>(q.size >> 20), static_cast<unsigned long long>(base));
    e.b = number;
    e.p = base;
    return st::SUCCESS;
}

// For submission a, up to b milliseconds.
NTSTATUS wait(Link& l, const Escape& e) {
    Header& h = *l.header;
    __atomic_fetch_add(&h.waiting, 1, __ATOMIC_SEQ_CST);
    NTSTATUS s = st::TIMEOUT;
    for (u32 ms = 0;;) {
        const u32 seen = h.completed;
        if (static_cast<i32>(seen - e.a) >= 0) s = st::SUCCESS;
        else if (h.lost) s = st::UNSUCCESSFUL;
        if (s != st::TIMEOUT || ms >= e.b) break;
        if (wait_word(&h.completed, seen, 50)) continue;
        ms += 50;
        std::lock_guard lk(g_mu);
        l.alive();
    }
    __atomic_fetch_sub(&h.waiting, 1, __ATOMIC_SEQ_CST);
    return s;
}

}  // namespace

bool gpu_fit() {
    Session& s = session();
    std::lock_guard lk(g_mu);
    bool first = !g_first;
    for (auto& [n, l] : g_links)
        if (l->alive()) first = false;
    if (g_first && !g_first->alive()) g_first = nullptr, first = true;
    if (s.unfit || s.losses >= kLosses || (s.apps_unfit && !is_start())) return false;
    std::string why;
    if (first && !(g_first = start(why))) return give_up(why, true), false;
    return true;
}

bool is_start() {
    static const bool yes = [] {
        std::u16string path = upcase(process().image_path);
        if (path.starts_with(u"\\??\\")) path.erase(0, 4);
        return path == u"C:\\PROGRAMS\\START\\STARTHOST.EXE";
    }();
    return yes;
}

void start_uses_warp(const char* why) {
    static std::mutex mu;
    static std::string said;
    Session& s = session();
    std::string now = why       ? why
                      : s.unfit ? s.why
                                : "the GPU was lost " + std::to_string(s.losses) + " times in this session";
    std::lock_guard lk(mu);
    if (std::exchange(said, now) != now) logf("[start] drawn by WARP, because %s", now.c_str());
}

// The driver has been asked for something this GPU lacks. Its devices are lost, as when the Vulkan process ends.
static NTSTATUS unfit(Link& l, u32 lacks) {
    std::string what;
    for (auto [bit, name] : {std::pair{LacksGeometry, "geometry shaders"}, {LacksStreamOut, "stream output"}, {LacksClips, "clip distances"},
                             {FailsForTest, "what POCKETNT_GPU_FAIL stands for"}})
        if (lacks & bit) what += (what.empty() ? "" : " and ") + std::string(name);
    const std::u16string& path = process().image_path;
    give_up(narrow(path.substr(path.rfind(u'\\') + 1)) + " needs " + what + ", which this GPU lacks");
    std::lock_guard lk(g_mu);
    l.counted = true;  // no loss: the session has given up already
    l.header->lost = 1;
    return st::SUCCESS;
}

// The process has just crashed: only count a GPU loss if a Vulkan child actually died,
// not when a Windows/.NET/XAML app throws an unrelated unhandled exception while pntgpu is healthy.
void gpu_program_crashed() {
    std::unique_lock lk(g_mu, std::try_to_lock);
    if (!lk || g_links.empty() || !session_has(SLOT_GPU)) return;
    bool died = false;
    for (auto& [n, l] : g_links)
        if (!l->alive()) died = true;
    if (!died) logf("[gpu] a program that draws with the GPU has crashed, but pntgpu is still alive (not counted as a loss)");
}

NTSTATUS gpu_escape(Escape& e) {
    if (e.op == Escape::Connect) return connect(e);
    auto l = find_link(e.link);
    if (!l) return st::INVALID_PARAMETER;
    switch (e.op) {
    case Escape::AddArena: return add_arena(*l, e);
    case Escape::Wake:
        syscall(SYS_futex, &l->header->sleeping, FUTEX_WAKE, 1, nullptr, nullptr, 0);
        return st::SUCCESS;
    case Escape::Wait: return wait(*l, e);
    case Escape::Unfit: return unfit(*l, e.a);
    case Escape::Copy: {  // for a 32-bit program, whose own memcpy is translated. All of both ranges has to be the program's
        CopyArgs args;
        auto& as = AddressSpace::get();
        if (!e.a || !as.readable(e.p, sizeof args)) return st::INVALID_PARAMETER;
        std::memcpy(&args, gp<const void>(e.p), sizeof args);
        if (!as.readable(args.src, e.a) || !as.writable(args.dst, e.a)) return st::ACCESS_VIOLATION;
        std::memcpy(gp<void>(args.dst), gp<const void>(args.src), e.a);
        return st::SUCCESS;
    }
    case Escape::Disconnect: {
        std::lock_guard lk(g_mu);
        l->alive();  // counts a loss that nobody has seen yet
        g_links.erase(e.link);
        return st::SUCCESS;
    }
    }
    return st::INVALID_PARAMETER;
}

}  // namespace pn::win32k
