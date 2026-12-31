#include "ril.hpp"

#include <algorithm>
#include <cstring>
#include <deque>
#include <mutex>
#include <vector>

#include "../log.hpp"
#include "../vm.hpp"
#include "../win32k/host.hpp"
#include "../win32k/session.hpp"
#include "afd.hpp"
#include "nsi.hpp"
#include "telephony.hpp"

namespace pn {

using namespace ril;

namespace {

// One handle. Every program with CellularAPI.dll has its own, and is told what it has asked for.
struct RilState {
    std::mutex mu;
    std::deque<std::vector<u8>> replies;  // before all news: the id of a call has to come before the call
    std::vector<u32> wanted;
    u64 listener = 0, seen = 0;
    std::vector<Part> parts;  // of a long message, until all are there
};

void push_reply(RilState& st, u32 result_code, u32 cmd_id, u64 ctx, const void* payload = nullptr, size_t plen = 0) {
    std::vector<u8> msg = bytes(Response{4, result_code, cmd_id, ctx});
    const u8* p = static_cast<const u8*>(payload);
    if (p) msg.insert(msg.end(), p, p + plen);
    std::lock_guard lk(st.mu);
    st.replies.push_back(std::move(msg));
}

struct Asked {
    RilState& st;
    const Request& req;
    const u8* params;
    u32 length;
    template <typename T>
    bool read(T& to) const { return length >= sizeof to && (std::memcpy(static_cast<void*>(&to), params, sizeof to), true); }
    template <typename T>
    void answer(const T& v) const { push_reply(st, 1, req.command, req.context, &v, sizeof v); }
    void well() const { push_reply(st, 1, req.command, req.context); }
    void refuse(u32 why) const {
        const Failure f{.result = why};
        push_reply(st, 2, req.command, req.context, &f, sizeof f);
    }
};

void want(const Asked& a) {
    u32 count = 0;
    if (!a.read(count) || count > (a.length - 4) / 4) return;
    std::vector<u32> codes(count);
    if (count) std::memcpy(codes.data(), a.params + 4, count * 4);
    std::lock_guard lk(a.st.mu);
    for (const u32 code : codes) {
        const auto is = std::find(a.st.wanted.begin(), a.st.wanted.end(), code);
        if (a.req.command == kDisable) {
            if (is != a.st.wanted.end()) a.st.wanted.erase(is);
            continue;
        }
        if (is != a.st.wanted.end()) continue;
        if (!a.st.listener) {
            a.st.wanted.push_back(code);
            continue;
        }
        // What came up to now it hears from listens(), and not a second time as news.
        win32k::UserGuard g;
        for (std::vector<u8> frame; next_news(a.st.listener, a.st.seen, a.st.wanted, frame);) a.st.replies.push_back(frame);
        a.st.wanted.push_back(code);
        listens(a.st.listener, code);
    }
}

void send(const Asked& a) {
    SendMessage m;
    if (!a.read(m)) return a.refuse(kPhoneFailure);
    const std::optional<Part> part = outgoing(m.message);
    if (!part) {
        PN_REFUSED("[ril] a message that is no text for a person (type 0x%x, parameters 0x%x)", m.message.type, m.message.params);
        return a.refuse(kNotSupported);
    }
    if (!line().card) return a.refuse(kNoCard);
    std::u16string text = part->text;
    if (part->total > 1) {
        // Windows waits for the answer to each part before it sends the next. Android splits a long text by itself, so the
        // parts are only gathered, and the last one gets the answer for all.
        std::lock_guard lk(a.st.mu);
        auto same = [&](const Part& p) { return p.reference == part->reference && p.total == part->total && p.to == part->to; };
        std::erase_if(a.st.parts, [&](const Part& p) { return !same(p) || p.number == part->number; });
        a.st.parts.push_back(*part);
        if (a.st.parts.size() < part->total) {
            Sent sent;
            sent.id = part->number;
            std::vector<u8> frame = bytes(Response{4, 1, a.req.command, a.req.context});
            put(frame, sent);
            a.st.replies.push_back(std::move(frame));
            return;
        }
        std::sort(a.st.parts.begin(), a.st.parts.end(), [](const Part& x, const Part& y) { return x.number < y.number; });
        text.clear();
        for (const Part& p : a.st.parts) text += p.text;
        a.st.parts.clear();
    }
    if (!send_text(a.st.listener, a.req.context, part->to, text)) a.refuse(kPhoneFailure);
}

// What there is only while the app has calls and messages. False: not one of these.
bool line_request(const Asked& a) {
    const Line l = line();
    auto with_card = [&](const auto& v) { l.card ? a.answer(v) : a.refuse(kNoCard); };
    switch (a.req.command) {
        case kEquipmentState: a.answer(u32{2}); break;  // all of it works; 3 is a radio that is off
        case kEnumerateSlots: a.answer(slots(l)); break;
        case kCardInfo: with_card(card(l)); break;
        case kImsi: {
            char digits[16] = {};
            std::snprintf(digits, sizeof digits, "%s", l.imsi().c_str());
            with_card(digits);
            break;
        }
        case kSubscriberNumbers: {
            if (l.number.empty()) return a.refuse(kNotSupported), true;
            SubscriberNumbers n;
            n.one.number = address(l.number);
            with_card(n);
            break;
        }
        case kLockState: {
            LockState s;
            u32 lock[2] = {};
            a.read(lock);
            s.key = lock[1];
            with_card(s);
            break;
        }
        case kExecutorConfig: {
            ExecutorConfig c;
            if (l.card) c.count = 1, c.apps[0] = kApp;
            a.answer(c);
            break;
        }
        case kRegistration: a.answer(registration(l)); break;
        case kSignal: a.answer(signal(l)); break;
        case kMessageService: a.answer(MessageService{}); break;
        case kRfState: a.answer(ExecutorRf{}); break;
        case kExecutorFocus: a.answer(ExecutorFocus{}); break;
        case kServiceCentre: a.answer(Address{}); break;  // Android has it, and tells no app
        case kDial: {
            Dial d;
            if (!a.read(d)) return a.refuse(kPhoneFailure), true;
            const std::u16string to = number(d.address);
            if (d.options & kDialEmergency) {  // never by us: Android's own dialler knows what this phone needs for it
                emergency_call(to);
                a.refuse(kPhoneFailure);
                break;
            }
            const u32 id = l.card && !to.empty() ? new_call(to) : 0;
            if (!id) return a.refuse(l.card ? kPhoneFailure : kNoCard), true;
            a.answer(id);
            begin_call(id);
            break;
        }
        case kManageCalls: {
            ManageCalls m;
            if (a.read(m) && win32k::tell_display("C do " + std::to_string(m.command) + " " + std::to_string(m.id))) a.well();
            else a.refuse(kPhoneFailure);
            break;
        }
        case kSendDtmf:
        case kStartDtmf:
        case kStopDtmf: {
            std::string tones;
            for (u32 i = 4; i < a.length && i < 4 + 256 && a.params[i]; ++i)
                if (std::strchr("0123456789*#ABCD", a.params[i])) tones += static_cast<char>(a.params[i]);
                else break;
            const bool stop = a.req.command == kStopDtmf;
            if (a.req.command == kStartDtmf) tones.resize(std::min<size_t>(tones.size(), 1));
            if (tones.empty() && !stop) return a.refuse(kPhoneFailure), true;
            const std::string what = stop ? "C tone-" : a.req.command == kStartDtmf ? "C tone+ " + tones : "C tone " + tones;
            if (win32k::tell_display(what)) a.well();
            else a.refuse(kPhoneFailure);
            break;
        }
        case kSendMessage: send(a); break;
        case kAcknowledge: {
            u32 ack[5] = {};  // size, executor, card, id, 1 it is stored
            if (!a.read(ack)) return a.refuse(kPhoneFailure), true;
            a.well();
            message_taken(ack[3], ack[4] == 1);
            break;
        }
        default: return false;
    }
    return true;
}

}  // namespace

std::shared_ptr<File> ril_open(const std::u16string& device) {
    if (device != u"PNTRIL") return nullptr;
    auto f = std::make_shared<File>();
    f->dev = Device::Ril;
    auto st = std::make_shared<RilState>();
    if (telephony_on()) {
        st->listener = new_listener(st->seen);
        retry_with_network();
    }
    f->state = st;
    PN_INFO("[ril] opened virtual RIL device");
    return f;
}

NTSTATUS ril_read(Call& c, const std::shared_ptr<File>& f, u64 buf, u32 len) {
    return submit_io(c, f, 0, [w = std::weak_ptr<File>(f), buf, len](NTSTATUS& s, u64& info, NTSTATUS end) {
        auto file = w.lock();
        if (end || !file) return s = end ? end : 0xC0000120, true;
        auto& st = *std::static_pointer_cast<RilState>(file->state);
        std::lock_guard lk(st.mu);
        if (st.replies.empty() && st.listener) {
            std::vector<u8> frame;
            if (next_news(st.listener, st.seen, st.wanted, frame)) st.replies.push_back(std::move(frame));
        }
        if (st.replies.empty()) return false;
        const auto& m = st.replies.front();
        // Without room it stays: rilproxy.dll reads the same message again with twice as much, and asserts on part of one.
        if (len < m.size()) return s = st::BUFFER_TOO_SMALL, info = 0, true;
        std::memcpy(gp<void>(buf), m.data(), m.size());
        info = m.size();
        s = st::SUCCESS;
        st.replies.pop_front();
        return true;
    });
}

NTSTATUS ril_write(Call& c, const std::shared_ptr<File>& f, u64 buf, u32 len) {
    if (len < sizeof(Request)) return st::INVALID_PARAMETER;
    std::vector<u8> all(gp<u8>(buf), gp<u8>(buf) + len);
    Request req{};
    std::memcpy(&req, all.data(), sizeof req);
    const u32 plen = len - static_cast<u32>(sizeof req);
    auto& st = *std::static_pointer_cast<RilState>(f->state);
    const Asked a{st, req, all.data() + sizeof req, plen};
    u32 p[3] = {};
    std::memcpy(p, a.params, std::min<size_t>(plen, sizeof p));
    // Whom somebody calls, and what they type or write, is nobody's business.
    const bool secret = req.command == kDial || req.command == kSendDtmf || req.command == kStartDtmf || req.command == kSendMessage;
    if (secret) PN_INFO("[ril] req type=%u cmd=%u (0x%x) plen=%u", req.type, req.command, req.command, plen);
    else PN_INFO("[ril] req type=%u cmd=%u (0x%x) plen=%u p=[0x%x, 0x%x, 0x%x] ctx=0x%llx", req.type, req.command, req.command, plen, p[0], p[1],
                 p[2], static_cast<unsigned long long>(req.context));

    switch (req.command) {
        case kEnable:
        case kDisable:
            want(a);
            a.well();
            break;
        case kFilterState: a.well(); break;
        case kDriverVersion: a.answer(u32{0x00020000}); break;  // 2.0: nothing optional, and the first form of every structure
        case kDevCaps:
            if (p[0] == 5) {  // RIL_CAPSTYPE_RADIOCONFIGURATION: the count, and {id, one executor, what it can, a second one} each
                const u32 resp[5] = {1, 0, 1, 0x3F, 0};
                a.answer(resp);
            } else {
                a.refuse(kPhoneFailure);
            }
            break;
        case kDeviceInfo: {  // (executor, which): text with its end
            static constexpr char16_t kInfo[] = u"000000000000000";
            a.answer(kInfo);
            break;
        }
        case kRadioConfiguration: a.answer(u32{0}); break;
        default:
            if (telephony_on() && line_request(a)) break;
            if (req.command == kEquipmentState) a.answer(u32{3});
            else if (req.command == kEnumerateSlots) a.answer(Slots{.state = 1});  // off, and no card
            else a.refuse(kPhoneFailure);
    }
    retry_io();
    complete_io(c, c.arg(1), c.arg(4), st::SUCCESS, len);
    return st::SUCCESS;
}

}  // namespace pn
