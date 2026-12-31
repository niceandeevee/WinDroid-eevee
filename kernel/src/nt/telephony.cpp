#include "telephony.hpp"

#include <unistd.h>

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <ctime>
#include <sstream>
#include <thread>
#include <utility>

#include "../boot.hpp"
#include "../log.hpp"
#include "../nt.hpp"
#include "../phone.hpp"
#include "../syscall.hpp"
#include "../win32k/host.hpp"
#include "../win32k/session.hpp"

namespace pn {

using namespace ril;
using win32k::sdeque;
using win32k::svector;
using win32k::UserGuard;

namespace {

struct News {
    u64 number = 0, to = 0;  // to: for one listener, which has its whole frame here; 0 for all that want the code
    u32 code = 0;
    svector<u8> frame;
};
struct PhoneCall {
    u32 id = 0, direction = 0, state = 0, why = 0;
    bool listed = false;  // the app has named it: when it does no more, the call is over
    char16_t number[64] = {}, name[64] = {};
};
struct Arrived {
    char key[24] = {};
    u32 first = 0, parts = 0, taken = 0;  // the ids that Windows acknowledges them by, and how many it has
    svector<u8> frames;                   // MessageIn, `parts` times
    svector<u8> had;                      // which of them, for two programs may acknowledge the same one
};
struct Sending { u32 token = 0; u64 to = 0, context = 0; };

constexpr size_t kMostNews = 96, kMostMessages = 64, kMostCalls = 8;

// The session's; the user lock guards it.
struct Telephony {
    bool told = false, card = false;
    u32 network = 0, bars = 0, country = 0;
    char op[4] = {};
    char16_t name[32] = {}, number[32] = {};
    PhoneCall calls[kMostCalls];
    u32 last_call = 0, last_token = 0, last_message = 0;
    u64 last_news = 0, last_listener = 0;
    sdeque<News> news;
    svector<Arrived> messages;
    svector<Sending> sending;
};
Telephony& telephony() { return win32k::shared_state<Telephony>(win32k::SLOT_TELEPHONY); }

void add_news(Telephony& t, u32 code, const std::vector<u8>& frame, u64 to = 0) {
    News n;
    n.number = ++t.last_news, n.to = to, n.code = code;
    n.frame.assign(frame.begin(), frame.end());
    t.news.push_back(std::move(n));
    while (t.news.size() > kMostNews) t.news.pop_front();
}
template <typename T>
void add_news(Telephony& t, u32 code, const T& what, u64 to = 0) {
    std::vector<u8> frame = bytes(Notification{5, code});
    put(frame, what);
    add_news(t, code, frame, to);
}

CallInfo progress(const PhoneCall& c) {
    CallInfo i;
    i.id = c.id, i.direction = c.direction, i.status = c.state;
    if (c.number[0]) {
        i.address = address(text(c.number));
        i.params |= 0x40;
    } else {
        i.number_shown = c.direction == kIncoming ? 2 : 3;
    }
    i.params |= 0x200;
    if (c.name[0]) {
        copy(i.description, text(c.name));
        i.params |= 0x100 | 0x400;
    }
    if (c.state == kDisconnected) {
        i.params |= 0x1000 | 0x2000;
        i.initiator = c.why == 3 ? kByUs : kByThem;
        i.reason = c.why == 1 ? kReasonBusy : c.why == 2 ? kReasonNetwork : kReasonNormal;
    }
    return i;
}

std::string hex(const std::string& s) {
    std::string h;
    for (const char c : s) {
        char two[3];
        std::snprintf(two, sizeof two, "%02x", static_cast<unsigned char>(c));
        h += two;
    }
    return h;
}
std::u16string from_hex(const std::string& h) {
    std::string s;
    if (h == "-") return {};
    for (size_t i = 0; i + 2 <= h.size(); i += 2) s += static_cast<char>(std::strtoul(h.substr(i, 2).c_str(), nullptr, 16));
    return widen(s);
}

// ---- what Windows' services read beside the radio ----
//
// On a phone WwanSvc publishes these states, from what the radio tells it (cellmanager in wwansvc.dll). It does not run here: the
// connections it is for are Android's. Without them no program has a line for messages, and Phone thinks the radio is off.
constexpr u64 kPower = 0x0D8A0B2EA3BC0875, kCan = 0x0D8A0B2EA3BC8075, kLines = 0x0D8A0B2EA3BDF475, kImsiState = 0x0D8A0B2EA3BE2075,
              kStatus = 0x0D8A0B2EA3BC2075, kStatusDetails = 0x0D8A0B2EA3BCA875, kBars = 0x0D8A0B2EA3BC1075, kSignalDetails = 0x0D8A0B2EA3BE7075;
struct Lines {                       // WNF_CELL_CONFIGURED_LINES_CAN0
    u32 one = 1, slot = 0, other = 0;
    u8 card[10] = {}, pad[2] = {};
    u32 count = 0;
    struct Id { u8 card[10], type, app[32]; } id[2] = {};
    u8 end[2] = {};
};
static_assert(sizeof(Lines) == 0x74 && offsetof(Lines, count) == 0x18 && sizeof(Lines::Id) == 0x2B);

Lines lines(const Line& l) {
    Lines s;
    if (!l.card) return s;
    const Card c = card(l);
    std::memcpy(s.card, c.id, sizeof s.card);
    std::memcpy(s.id[0].card, c.id, sizeof s.card);
    s.id[0].type = kUsim;
    s.count = 1;
    return s;
}

template <typename T>
void publish(u64 name, const T& v) { publish_wnf(name, &v, sizeof v); }

void publish_line(const Line& l) {
    publish(kPower, u32{3});  // on
    publish(kCan, u32{1});
    struct { u32 count; char16_t digits[2][16]; } imsi{};
    static_assert(sizeof imsi == 0x44);
    if (l.card) {
        imsi.count = 1;
        copy(imsi.digits[0], widen(l.imsi()));
    }
    publish(kImsiState, imsi);
    publish(kLines, lines(l));
    const Registration r = registration(l);
    publish(kStatus, r.state);
    struct { u32 count; Registration all[2]; } details{1, {r, {}}};
    static_assert(sizeof details == 0x1DC);
    publish(kStatusDetails, details);
}
void publish_signal(const Line& l) {
    const Signal s = signal(l);
    publish(kBars, s.bars);
    struct { u32 count; Signal all[2]; } details{1, {s, {}}};
    static_assert(sizeof details == 0x3C);
    publish(kSignalDetails, details);
}

// ---- the app's lines ----
void line_of_phone(std::istringstream& in) {
    int card = 0;
    u32 network = 0, bars = 0, country = 0;
    std::string op, name, number;
    if (!(in >> card >> network >> bars >> country >> op >> name >> number)) return;
    if (op == "-" || op.size() > 3) op.clear();
    Line before, now;
    bool first;
    {
        UserGuard g;
        Telephony& t = telephony();
        before = line();
        first = !std::exchange(t.told, true);
        t.card = card, t.network = card ? std::min(network, 2u) : 0, t.bars = std::min(bars, 5u), t.country = std::min(country, 999u);
        std::snprintf(t.op, sizeof t.op, "%s", op.c_str());
        copy(t.name, from_hex(name));
        copy(t.number, from_hex(number));
        now = line();
        const bool other_card = first || before.card != now.card || before.country != now.country || before.op != now.op;
        const bool other_network = other_card || before.network != now.network || before.name != now.name;
        const bool other_signal = other_network || before.bars != now.bars;
        if (!other_signal && before.number == now.number) return;
        if (other_card) add_news(t, kSlotsChanged, slots(now));
        if (other_network) add_news(t, kRegistrationChanged, registration(now));
        if (other_signal) add_news(t, kSignalChanged, signal(now));
        first = other_network;
        if (other_card && now.card)
            // A program ties the network to the card it has read. It reads the card only now, and a real phone finds the network
            // seconds later: so it is said again.
            std::thread([] {
                for (const int s : {2, 6}) {
                    ::sleep(s);
                    {
                        UserGuard g;
                        add_news(telephony(), kRegistrationChanged, registration(line()));
                    }
                    phone().changed.notify_all();
                }
            }).detach();
    }
    // Always in the log, as it says whether Windows can have calls at all. Not for every change of the signal.
    if (first) logf("[phone] %s, network %u, signal %u", now.card ? "a card" : "no card", now.network, now.bars);
    else PN_INFO("[phone] signal %u", now.bars);
    if (first) publish_line(now);
    publish_signal(now);
}

void lines_of_calls(std::istringstream& in) {
    std::vector<PhoneCall> now;
    for (PhoneCall c; now.size() < kMostCalls;) {
        std::string number, name;
        if (!(in >> c.id >> c.direction >> c.state >> c.why >> number >> name)) break;
        if (!c.id || (c.direction != kIncoming && c.direction != kOutgoing) || c.state < kNewOutgoing || c.state > kOnHold) continue;
        copy(c.number, from_hex(number));
        copy(c.name, from_hex(name));
        c.listed = true;
        now.push_back(c);
    }
    UserGuard g;
    Telephony& t = telephony();
    auto change = [&](PhoneCall& is, u32 state, u32 why) {
        if (is.state == state) return;
        is.state = state, is.why = why;
        PN_INFO("[phone] call %u: %s", is.id, state == kConnected ? "on" : state == kOnHold ? "held" : state == kDisconnected ? "over" : "begins");
        add_news(t, kCallProgress, progress(is));
        if (state == kDisconnected) is = {};
    };
    for (PhoneCall& c : t.calls)
        if (c.id && c.listed && std::none_of(now.begin(), now.end(), [&](const PhoneCall& n) { return n.id == c.id; })) change(c, kDisconnected, 0);
    for (const PhoneCall& n : now) {
        PhoneCall* c = std::find_if(std::begin(t.calls), std::end(t.calls), [&](const PhoneCall& o) { return o.id == n.id; });
        if (c == std::end(t.calls)) {
            if (n.state == kDisconnected) continue;
            c = std::find_if(std::begin(t.calls), std::end(t.calls), [](const PhoneCall& o) { return !o.id; });
            if (c == std::end(t.calls)) continue;
            *c = n;
            c->state = 0;
        }
        c->listed = true;
        change(*c, n.state, n.why);
    }
}

Time time_of(u64 ms) {
    const time_t s = static_cast<time_t>(ms / 1000);
    tm u{};
    gmtime_r(&s, &u);
    const auto w = [](int v) { return static_cast<u16>(v); };
    return {w(u.tm_year + 1900), w(u.tm_mon + 1), w(u.tm_wday), w(u.tm_mday), w(u.tm_hour), w(u.tm_min), w(u.tm_sec), static_cast<u16>(ms % 1000)};
}

void line_of_messages(std::istringstream& in) {
    std::string what;
    in >> what;
    if (what == "sent") {
        u32 token = 0, well = 0;
        if (!(in >> token >> well)) return;
        UserGuard g;
        Telephony& t = telephony();
        const auto s = std::find_if(t.sending.begin(), t.sending.end(), [&](const Sending& o) { return o.token == token; });
        if (s == t.sending.end()) return;
        std::vector<u8> frame = bytes(Response{4, well ? 1u : 2u, kSendMessage, s->context});
        Sent sent;
        sent.id = token & 0xFF;
        if (well) put(frame, sent);
        else put(frame, Failure{.result = kPhoneFailure});
        add_news(t, 0, frame, s->to);
        t.sending.erase(s);
        PN_INFO("[phone] message %u: %s", token, well ? "sent" : "not sent");
        return;
    }
    std::string key, from, body;
    u64 ms = 0;
    if (what != "in" || !(in >> key >> ms >> from >> body) || key.size() >= sizeof Arrived{}.key) return;
    UserGuard g;
    Telephony& t = telephony();
    if (t.messages.size() >= kMostMessages ||  // the app has it, and says it again
        std::any_of(t.messages.begin(), t.messages.end(), [&](const Arrived& m) { return key == m.key; })) return;
    const std::vector<MessageIn> parts = incoming(from_hex(from), from_hex(body), time_of(ms), t.last_message + 1);
    Arrived m;
    std::snprintf(m.key, sizeof m.key, "%s", key.c_str());
    m.first = t.last_message + 1, m.parts = static_cast<u32>(parts.size());
    m.had.resize(m.parts);
    t.last_message += m.parts;
    for (const MessageIn& p : parts) {
        const u8* b = reinterpret_cast<const u8*>(&p);
        m.frames.insert(m.frames.end(), b, b + sizeof p);
        add_news(t, kMessageCame, p);
    }
    t.messages.push_back(std::move(m));
    PN_INFO("[phone] a message, in %zu parts", parts.size());
}

}  // namespace

bool telephony_on() {
    static const bool on = [] {
        const char* e = std::getenv("POCKETNT_TELEPHONY");
        return e && *e == '1' && windows_mobile();
    }();
    return on;
}

void telephony_init() {
    if (telephony_on()) return logf("[phone] Windows has the phone in this session");
    // The drive keeps the lines of the last session that had one. Without a radio nobody else takes them back.
    if (wnf_has_data(kLines)) publish(kLines, Lines{});
}

bool telephony_line(const std::string& line) {
    if (line.size() < 2 || line[1] != ' ' || !std::strchr("PCS", line[0])) {
        if (line != "C") return false;  // no calls
    }
    if (!telephony_on()) return true;
    std::istringstream in(line.substr(1));
    if (line[0] == 'P') line_of_phone(in);
    else if (line[0] == 'C') lines_of_calls(in);
    else line_of_messages(in);
    phone().changed.notify_all();
    return true;
}

namespace ril {

std::string Line::imsi() const {
    char country3[8];
    std::snprintf(country3, sizeof country3, "%03u", country);
    std::string s = country3 + op;
    s.resize(14, '0');
    return s + "1";
}

Line line() {
    UserGuard g;
    const Telephony& t = telephony();
    return {t.card, t.network, t.bars, t.country, t.op, text(t.name), text(t.number)};
}

Slots slots(const Line& l) {
    Slots s;
    s.state = l.card ? kSlotActive : kSlotEmpty;
    return s;
}

Card card(const Line& l) {
    Card c;
    // 89 and the operator, as a card's number begins; the rest is not the card's own. Two digits in a byte, the first one below.
    const std::string digits = "89" + l.imsi() + "00F";
    for (size_t i = 0; i < sizeof c.id; ++i) {
        const auto v = [&](size_t at) { return digits[at] == 'F' ? 0xF : digits[at] - '0'; };
        c.id[i] = static_cast<u8>(v(2 * i) | v(2 * i + 1) << 4);
    }
    return c;
}

Registration registration(const Line& l) {
    Registration r;
    r.params = 1 | 4;  // executor, state
    r.state = l.network == 1 ? kHome : l.network == 2 ? kRoaming : kUnregistered;
    if (l.card) r.app = kApp, r.params |= 2;
    if (!l.network) return r;
    r.params |= 8 | 0x40 | 0x80 | 0x100;  // technology, names, voice, network code
    copy(r.names.full, l.name);
    copy(r.names.brief, l.name);
    copy(r.names.digits, widen(l.imsi().substr(0, 3) + l.op));
    r.names.params = 1 | 2 | 4 | 0x10;
    r.code.mcc = l.country;
    r.code.mnc = static_cast<u32>(std::strtoul(l.op.c_str(), nullptr, 10));
    return r;
}

Signal signal(const Line& l) {
    Signal s;
    s.bars = l.network ? l.bars : 0;
    s.strength = s.bars * 20;
    return s;
}

u64 new_listener(u64& seen) {
    UserGuard g;
    seen = telephony().last_news;
    return ++telephony().last_listener;
}

bool next_news(u64 listener, u64& seen, const std::vector<u32>& wanted, std::vector<u8>& frame) {
    UserGuard g;
    Telephony& t = telephony();
    if (t.last_news <= seen) return false;
    for (auto n = t.news.begin(); n != t.news.end(); ++n) {
        if (n->number <= seen) continue;
        seen = n->number;
        if (n->to ? n->to != listener : std::find(wanted.begin(), wanted.end(), n->code) == wanted.end()) continue;
        frame.assign(n->frame.begin(), n->frame.end());
        return true;
    }
    return false;
}

void listens(u64 listener, u32 code) {
    UserGuard g;
    Telephony& t = telephony();
    if (code == kCallProgress) {
        for (const PhoneCall& c : t.calls)
            if (c.id && c.state) add_news(t, code, progress(c), listener);
    } else if (code == kMessageCame) {
        // Those that came before anybody took messages.
        for (const Arrived& m : t.messages)
            for (u32 i = 0; i < m.parts; ++i) {
                MessageIn p;
                std::memcpy(static_cast<void*>(&p), m.frames.data() + i * sizeof p, sizeof p);
                add_news(t, code, p, listener);
            }
    }
}

u32 new_call(const std::u16string& number) {
    UserGuard g;
    Telephony& t = telephony();
    PhoneCall* c = std::find_if(std::begin(t.calls), std::end(t.calls), [](const PhoneCall& o) { return !o.id; });
    if (c == std::end(t.calls)) return 0;
    *c = {};
    c->id = t.last_call = t.last_call % 999 + 1;
    c->direction = kOutgoing;
    copy(c->number, number);
    return c->id;
}

void begin_call(u32 id) {
    auto now = [&](u32 state) {
        std::u16string number;
        {
            UserGuard g;
            Telephony& t = telephony();
            for (PhoneCall& c : t.calls)
                if (c.id == id) {
                    number = text(c.number);
                    c.state = state, c.why = state == kDisconnected ? 2 : 0;
                    add_news(t, kCallProgress, progress(c));
                    if (state == kDisconnected) c = {};
                }
        }
        phone().changed.notify_all();
        return number;
    };
    const std::u16string number = now(kNewOutgoing);
    if (!win32k::tell_display("C dial " + std::to_string(id) + " " + hex(narrow(number)))) now(kDisconnected);  // no app
}

bool emergency_call(const std::u16string& number) { return win32k::tell_display("C emergency " + hex(narrow(number))); }

bool send_text(u64 listener, u64 context, const std::u16string& to, const std::u16string& text) {
    std::string token;
    {
        UserGuard g;
        Telephony& t = telephony();
        t.sending.push_back({++t.last_token, listener, context});
        if (t.sending.size() > 64) t.sending.erase(t.sending.begin());
        token = std::to_string(t.last_token);
    }
    constexpr size_t kPiece = 1800;  // a line for the app has 4096 characters at most
    const std::string all = narrow(text);
    bool well = true;
    for (size_t at = 0; well && at < all.size(); at += kPiece) well = win32k::tell_display("S text " + token + " " + hex(all.substr(at, kPiece)));
    if (well && win32k::tell_display("S send " + token + " " + hex(narrow(to)))) return true;
    UserGuard g;
    auto& s = telephony().sending;
    std::erase_if(s, [&](const Sending& o) { return std::to_string(o.token) == token; });
    return false;
}

void message_taken(u32 id, bool well) {
    std::string key;
    {
        UserGuard g;
        Telephony& t = telephony();
        const auto m = std::find_if(t.messages.begin(), t.messages.end(), [&](const Arrived& o) { return id >= o.first && id < o.first + o.parts; });
        if (m == t.messages.end()) return;
        if (!well) {
            PN_INFO("[phone] Windows has not taken message %u", id);
            return;
        }
        u8& had = m->had[id - m->first];
        m->taken += !had, had = 1;
        if (m->taken < m->parts) return;
        key = m->key;
        t.messages.erase(m);
    }
    win32k::tell_display("S ack " + key);
}

}  // namespace ril
}  // namespace pn
