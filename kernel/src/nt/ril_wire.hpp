// What Windows and a phone's radio say to each other through the RIL device: the structures, and the texts of messages.
// The layouts are those of rilapitypes.h in Microsoft's WDK, whose names are in the comments. How they are framed was read
// from rilproxy.dll of 10.0.17763 (docs/research/02-kernel.md, section 29): the phone's own files were not at hand.
//
// Nothing of the kernel is needed here, so that it can be compiled and compared with Microsoft's header on a PC.
#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <optional>
#include <string>
#include <vector>

namespace pn::ril {

using u8 = std::uint8_t;
using u16 = std::uint16_t;
using u32 = std::uint32_t;
using u64 = std::uint64_t;

// ---- the frames ----
#pragma pack(push, 1)
struct Request { u32 type, command; u64 context; };                  // type 3, with WriteFile; parameters follow
struct Response { u32 type, result, command; u64 context; };         // type 4, with ReadFile; result 1 well, 2 a Failure
struct Notification { u32 type, code; };                             // type 5
#pragma pack(pop)
static_assert(sizeof(Request) == 0x10 && sizeof(Response) == 0x14 && sizeof(Notification) == 8);
struct Failure { u32 size = sizeof(Failure), zero = 0, result, another = 0; };

constexpr u32 kPhoneFailure = 0x81000001, kNotSupported = 0x81000005, kNoCard = 0x81000006;

enum Command : u32 {
    kEnable = 3, kDisable = 4, kDriverVersion = 5, kDevCaps = 6, kDeviceInfo = 7, kEquipmentState = 8, kFilterState = 0xA,
    kEnumerateSlots = 0xC, kCardInfo = 0xD, kImsi = 0x13, kSubscriberNumbers = 0x14, kLockState = 0x15, kRadioConfiguration = 0x25,
    kExecutorConfig = 0x27, kRegistration = 0x2C, kSignal = 0x2D, kDial = 0x31, kManageCalls = 0x32, kSendDtmf = 0x43,
    kStartDtmf = 0x44, kStopDtmf = 0x45, kMessageService = 0x46, kSendMessage = 0x4F, kServiceCentre = 0x50, kRfState = 0x72,
    kExecutorFocus = 0x6F, kAcknowledge = 0x69,
};
constexpr u32 kNews = 0x10000000;  // the class of all notifications
enum News : u32 {
    kSlotsChanged = kNews | 0x104, kRegistrationChanged = kNews | 0x10D, kSignalChanged = kNews | 0x114, kCallProgress = kNews | 0x118,
    kMessageCame = kNews | 0x122,
};

// ---- the card, the network ----
constexpr u32 kApp = 1;       // HUICCAPP of the one application on the card
constexpr u32 kUsim = 5;      // RIL_UICCAPPTYPE
constexpr u32 kSlotEmpty = 3, kSlotActive = 5;
constexpr u32 kUmts = 8;      // RIL_SYSTEMTYPE; LTE alone is no voice line for PhoneProviders.dll
constexpr u32 kUnregistered = 1, kHome = 2, kRoaming = 5;

struct Slots { u32 size = sizeof(Slots), params = 3, count = 1, state; };                             // RILUICCSLOTINFO
struct App {                                                                                          // RILUICCAPPINFO
    u32 size = sizeof(App), params = 7, app = kApp, type = kUsim, id_length = 0;
    u8 id[32] = {};
    u32 name_length = 0;
    char name[256] = {};
    u32 pins = 0;
    u8 pin[8] = {};
};
struct Card {                                                                                         // RILUICCCARDINFO
    u32 size = sizeof(Card), params = 0xF, is_virtual = 0;
    u8 id[10] = {}, pad[2] = {};
    u32 count = 1;
    App app;
};
struct LockState { u32 size = sizeof(LockState), params = 0xF, app = kApp, key, state = 1 /* verified, and no PIN asked */, tries = 3, unblock = 10; };
struct OperatorNames {                                                                                // RILOPERATORNAMES
    u32 size = sizeof(OperatorNames), params = 0, system = kUmts;
    char16_t full[32] = {}, brief[16] = {}, digits[16] = {}, country[8] = {};
};
struct NetworkCode { u32 size = sizeof(NetworkCode), params = 7, executor = 0, mcc = 0, mnc = 0, sid = 0, nid = 0, ri = 0; };
struct AccessTechnology { u32 size = sizeof(AccessTechnology), params = 1, system = kUmts, kind = 0; };
struct Registration {                                                                                 // RILREGSTATUSINFO
    u32 size = sizeof(Registration), params = 0, executor = 0, app = 0, state = kUnregistered;
    AccessTechnology technology;
    u32 caps = 0, reject = 0;
    OperatorNames names;
    u32 voice = 1;  // 3GPP
    NetworkCode code;
};
struct Signal { u32 size = sizeof(Signal), params = 0xF, executor = 0, system = kUmts, bars = 0, strength = 0, snr = 0; };
struct ExecutorConfig { u32 size = sizeof(ExecutorConfig), flags = 0, count = 0, apps[2] = {}; };
struct ExecutorFocus { u32 size = sizeof(ExecutorFocus), params = 3, count = 1, focus[2] = {1, 0}; };
struct ExecutorRf { u32 size = sizeof(ExecutorRf), params = 3, executor = 0, on = 1; };
struct MessageService { u32 size = sizeof(MessageService), params = 7, support = 0, used = 0, total = 0; };

struct Address {                                                                                      // RILADDRESS
    u32 size = sizeof(Address), params = 0, type = 0, plan = 0;
    char16_t text[256] = {};
};
constexpr u32 kInternational = 1, kAlphanumeric = 5;
struct SubscriberNumber { u32 size = sizeof(SubscriberNumber), params = 1; Address number; char16_t description[256] = {}; u32 service = 0; };
struct SubscriberNumbers { u32 size = sizeof(SubscriberNumbers), count = 1; SubscriberNumber one; };

static_assert(sizeof(Slots) == 0x10 && sizeof(App) == 0x144 && offsetof(App, pins) == 0x138);
static_assert(sizeof(Card) == 0x160 && offsetof(Card, id) == 0xC && offsetof(Card, count) == 0x18 && offsetof(Card, app) == 0x1C);
static_assert(sizeof(LockState) == 0x1C && sizeof(OperatorNames) == 0x9C && sizeof(NetworkCode) == 0x20);
static_assert(sizeof(Registration) == 0xEC && offsetof(Registration, names) == 0x2C && offsetof(Registration, voice) == 0xC8);
static_assert(sizeof(Signal) == 0x1C && sizeof(ExecutorConfig) == 0x14 && sizeof(ExecutorFocus) == 0x14 && sizeof(ExecutorRf) == 0x10);
static_assert(sizeof(MessageService) == 0x14 && sizeof(Address) == 0x210 && sizeof(SubscriberNumber) == 0x41C && sizeof(SubscriberNumbers) == 0x424);

// ---- calls ----
constexpr u32 kIncoming = 1, kOutgoing = 2;
constexpr u32 kNewOutgoing = 2, kNewIncoming = 3, kConnected = 4, kDisconnected = 5, kOnHold = 6;     // RILCALLINFOSTATUS
constexpr u32 kByUs = 2, kByThem = 3;
constexpr u32 kReasonBusy = 2, kReasonNetwork = 3, kReasonNormal = 0xB;
struct CallInfo {                                                                                     // RILCALLINFO_V1
    u32 size = sizeof(CallInfo), params = 0x3F, executor = 0, id = 0, direction = 0, status = 0, type = 1 /* voice */, party = 1;
    Address address;
    u32 sub_address[0x20C / 4] = {};
    char16_t description[256] = {};
    u32 number_shown = 1, name_shown = 1;  // 1 valid, 2 withheld, 3 not known
    u32 alien = 0, initiator = 1, reason = 1;
    u32 details[3] = {};
};
static_assert(sizeof(CallInfo) == 0x65C && offsetof(CallInfo, description) == 0x43C && offsetof(CallInfo, number_shown) == 0x63C &&
              offsetof(CallInfo, details) == 0x650);
struct Dial { u32 executor; Address address; u32 options; };                                          // RILDIALPARAMS_V1
constexpr u32 kDialEmergency = 4;
struct ManageCalls { u32 executor, command, id; };                                                    // RILMANAGECALLSPARAMS_V1
static_assert(sizeof(Dial) == 0x218 && sizeof(ManageCalls) == 0xC);

// ---- messages ----
struct Time { u16 year = 0, month = 0, week_day = 0, day = 0, hour = 0, minute = 0, second = 0, ms = 0; };
struct Coding { u32 size = sizeof(Coding), params = 9, type = 1, flags = 0, cls = 0, alphabet = 0, indication = 0, language = 0; };
constexpr u32 kGsm = 1, k8Bit = 2, kUcs2 = 3;                                                         // of a Coding
constexpr u32 kDeliver = 0x10001, kSubmit = 0x20001;
// RILMESSAGE is a union; both of its kinds that are of use here have their texts at places of their own.
struct Message {
    u32 size = sizeof(Message), params = 0;
    Address centre;
    u32 type = 0, flags = 0;
    u8 body[0xA5C - 0x220] = {};
};
struct Deliver { Address from; u32 protocol; Coding coding; Time time; u32 id, header_length, length; u8 header[256], text[512]; };
struct Submit {
    Address to;
    u32 protocol;
    Coding coding;
    u32 validity_format;
    Time validity;
    u32 id, header_length, length;
    u8 header[256], text[512];
};
struct MessageIn { u32 size = sizeof(MessageIn), executor = 0, app = kApp, acknowledge = 0; Message message; };   // RILMESSAGEIN_V1
struct SendMessage { u32 executor, app; Message message; u32 options; };                              // RILSENDMSGPARAMS
struct Sent { u32 size = sizeof(Sent), params = 0x3F, result = 0, cdma[2] = {}, transport = 0, relay = 0, id = 0; };  // RILSENDMSGRESPONSE
static_assert(sizeof(Coding) == 0x20 && sizeof(Message) == 0xA5C && offsetof(Message, type) == 0x218 && offsetof(Message, body) == 0x220);
static_assert(sizeof(Deliver) == 0x550 && offsetof(Deliver, time) == 0x234 && offsetof(Deliver, header) == 0x250);
static_assert(sizeof(Submit) == 0x554 && offsetof(Submit, validity) == 0x238 && offsetof(Submit, header) == 0x254);
static_assert(sizeof(MessageIn) == 0xA6C && sizeof(SendMessage) == 0xA68 && sizeof(Sent) == 0x20);

template <typename T>
void put(std::vector<u8>& to, const T& v) {
    const u8* p = reinterpret_cast<const u8*>(&v);
    to.insert(to.end(), p, p + sizeof v);
}
template <typename T>
std::vector<u8> bytes(const T& v) {
    std::vector<u8> b;
    put(b, v);
    return b;
}
template <size_t N>
void copy(char16_t (&to)[N], const std::u16string& from) {
    const size_t n = from.size() < N - 1 ? from.size() : N - 1;
    std::memcpy(to, from.data(), n * 2);
    to[n] = 0;
}
template <size_t N>
std::u16string text(const char16_t (&from)[N]) {
    size_t n = 0;
    while (n < N && from[n]) ++n;
    return std::u16string(from, n);
}

inline Address address(const std::u16string& number) {
    Address a;
    if (number.empty()) return a;
    a.params = 7;
    a.plan = 1;  // telephone
    size_t digits = 0;
    for (char16_t c : number) digits += c >= u'0' && c <= u'9';
    const bool plus = number[0] == u'+';
    if (!plus && digits * 2 < number.size()) a.type = kAlphanumeric;  // "Vodafone"
    else if (plus) a.type = kInternational;
    copy(a.text, plus ? number.substr(1) : number);
    return a;
}
inline std::u16string number(const Address& a) {
    std::u16string n = text(a.text);
    if ((a.params & 1) && a.type == kInternational && !n.empty() && n[0] != u'+') n.insert(n.begin(), u'+');
    return n;
}

// A text that came, in as many parts as a radio would have got: 70 characters, or 67 each beside the header that joins them.
// Windows takes three alphabets, and this one holds every text.
inline std::vector<MessageIn> incoming(const std::u16string& from, const std::u16string& text, const Time& time, u32 first_id) {
    std::vector<std::u16string> parts;
    if (text.size() <= 70) parts.push_back(text);
    else for (size_t at = 0; at < text.size();) {
        size_t n = text.size() - at < 67 ? text.size() - at : 67;
        if (at + n < text.size() && (text[at + n - 1] & 0xFC00) == 0xD800) --n;  // the halves of one character stay together
        parts.push_back(text.substr(at, n));
        at += n;
    }
    if (parts.size() > 255) parts.resize(255);
    std::vector<MessageIn> all;
    for (size_t i = 0; i < parts.size(); ++i) {
        MessageIn m;
        m.acknowledge = first_id + static_cast<u32>(i);
        m.message.type = kDeliver;
        Deliver d{};
        d.from = address(from);
        d.coding = Coding{};
        d.coding.alphabet = kUcs2;
        d.time = time;
        d.length = static_cast<u32>(parts[i].size());
        for (size_t c = 0; c < parts[i].size(); ++c) d.text[2 * c] = static_cast<u8>(parts[i][c] >> 8), d.text[2 * c + 1] = static_cast<u8>(parts[i][c]);
        //                 type  sender  its time  protocol  coding  length     text
        m.message.params = 2 |   8 |     0x40 |    0x200 |   0x800 | 0x1000000 | 0x8000000;
        if (parts.size() > 1) {
            const u8 header[] = {0, 3, static_cast<u8>(first_id), static_cast<u8>(parts.size()), static_cast<u8>(i + 1)};
            std::memcpy(d.header, header, sizeof header);
            d.header_length = sizeof header;
            m.message.params |= 4 | 0x800000 | 0x4000000;
            m.message.flags = 4;  // there is a header
        }
        std::memcpy(m.message.body, &d, sizeof d);
        all.push_back(m);
    }
    return all;
}

// GSM 03.38: what the numbers from 0 are, and those after an escape.
inline std::u16string from_gsm(const u8* p, size_t n) {
    static constexpr char16_t kBasic[129] =
        u"@\u00A3$\u00A5\u00E8\u00E9\u00F9\u00EC\u00F2\u00C7\n\u00D8\u00F8\r\u00C5\u00E5"
        u"\u0394_\u03A6\u0393\u039B\u03A9\u03A0\u03A8\u03A3\u0398\u039E\x1B\u00C6\u00E6\u00DF\u00C9"
        u" !\"#\u00A4%&'()*+,-./0123456789:;<=>?"
        u"\u00A1" u"ABCDEFGHIJKLMNOPQRSTUVWXYZ\u00C4\u00D6\u00D1\u00DC\u00A7"
        u"\u00BF" u"abcdefghijklmnopqrstuvwxyz\u00E4\u00F6\u00F1\u00FC\u00E0";
    std::u16string s;
    for (size_t i = 0; i < n; ++i) {
        const u8 c = p[i] & 0x7F;
        if (c != 0x1B) {
            s += kBasic[c];
            continue;
        }
        if (++i >= n) break;
        switch (p[i] & 0x7F) {
            case 0x0A: s += u'\f'; break;
            case 0x14: s += u'^'; break;
            case 0x28: s += u'{'; break;
            case 0x29: s += u'}'; break;
            case 0x2F: s += u'\\'; break;
            case 0x3C: s += u'['; break;
            case 0x3D: s += u'~'; break;
            case 0x3E: s += u']'; break;
            case 0x40: s += u'|'; break;
            case 0x65: s += u'\u20AC'; break;
            default: s += u' ';
        }
    }
    return s;
}

struct Part { std::u16string to, text; u32 reference = 0, total = 1, number = 1; };
// What Windows wants sent. Nothing: not a text (settings for a phone, pictures of an operator), which Android sends for no app.
inline std::optional<Part> outgoing(const Message& m) {
    if (m.type != kSubmit) return std::nullopt;
    Submit s;
    std::memcpy(&s, m.body, sizeof s);
    Part p;
    p.to = number(s.to);
    if (p.to.empty() || !(m.params & 0x8000000)) return std::nullopt;
    if (s.coding.alphabet == kGsm && s.length <= sizeof s.text) p.text = from_gsm(s.text, s.length);
    else if (s.coding.alphabet == kUcs2 && s.length <= sizeof s.text / 2)
        for (u32 i = 0; i < s.length; ++i) p.text += static_cast<char16_t>(s.text[2 * i] << 8 | s.text[2 * i + 1]);
    else return std::nullopt;
    if ((m.params & 0x4000000) && s.header_length <= sizeof s.header)
        for (u32 at = 0; at + 2 <= s.header_length;) {
            const u8 kind = s.header[at], n = s.header[at + 1];
            const u8* v = s.header + at + 2;
            if (at + 2 + n > s.header_length) return std::nullopt;
            if (kind == 0 && n == 3) p.reference = v[0], p.total = v[1], p.number = v[2];
            else if (kind == 8 && n == 4) p.reference = 0x10000u | static_cast<u32>(v[0] << 8 | v[1]), p.total = v[2], p.number = v[3];
            else if (kind == 4 || kind == 5) return std::nullopt;  // to a port: for a program, not for a person
            at += 2 + n;
        }
    if (!p.total || !p.number || p.number > p.total) return std::nullopt;
    return p;
}

}  // namespace pn::ril
