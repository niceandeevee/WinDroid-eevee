// See bluetooth.hpp. Windows has two ways to its Bluetooth, and neither needs a service of Windows' here:
//
// The devices. Programs ask for them with DevCreateObjectQuery: association endpoints, one for each device that is paired, and
// containers, which is what the user takes for one device. On a computer the Device Association Service answers with what
// bthserv has put there, which has it from the driver (DafBthSynchronize). This kernel answers such queries itself (nt/pnp.cpp),
// so it puts the devices into its store, with the properties that dafBth.dll gives them (DafBthGetAepProperties).
//
// The switch. RmSvc turns radios on and off for the settings and the action centre, and BthRadioMedia.dll does it for Bluetooth. It
// waits for an interface of the class kBluetoothRadio, opens it, and asks for its event kStateChanged. A radio of another
// class, kSwitchable, tells it by properties that the driver has the switch, not bthserv; there it reads the state with
// 0x411180 and sets it with 0x411184: {u32: 1 or 2 is on, 4 is off} [read from the code of Windows 10.0.17763, as all here;
// that the phone's 10.0.15254 does the same is a guess].
//
// What there is not: looking for new devices, pairing, and what programs would talk to over Bluetooth. Such requests fail,
// and the log has them.
#include "bluetooth.hpp"

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sstream>
#include <thread>
#include <vector>

#include "../boot.hpp"
#include "../log.hpp"
#include "../phone.hpp"
#include "../vm.hpp"
#include "../win32k/host.hpp"
#include "../win32k/session.hpp"
#include "afd.hpp"
#include "nsi.hpp"
#include "wifi.hpp"

namespace pn {

using namespace devices;
using win32k::UserGuard;

namespace {

constexpr Guid kSwitchable = guid("92383b0e-f90e-4ac9-8d44-8c2d0d0ebda2");    // GUID_BLUETOOTH_RADIO_STATE_INTERFACE_CLASS
constexpr Guid kStateChanged = guid("b74983cd-c2d9-4e38-b80e-5472fc108b4b");  // GUID_BLUETOOTH_RM_STATE_CHANGED
constexpr Guid kClassic = guid("e0cbf06c-cd8b-4647-bb8a-263b43f0f974"), kLowEnergy = guid("bb7bb05e-5972-42b5-94fc-76eaa7084d49");  // DAF_ProtocolId_...

constexpr u32 kGetLocalInfo = 0x410000, kGetState = 0x411180, kSetState = 0x411184;
constexpr u32 kIsOn = 1, kOn = 2, kOff = 4;

// The address that Android tells an app that asks for the phone's own.
constexpr u64 kOwnAddress = 0x020000000000;
constexpr u8 kVersion = 8;  // 4.2, as phones of the time have it

struct Paired {
    u64 address = 0;
    u32 cls = 0, kinds = 0;
    bool connected = false;
    char16_t name[64] = {};
};
constexpr size_t kMost = 32;

// The session's; the user lock guards it.
struct Air {
    bool on = false;
    char name[248] = {};
    u32 count = 0;
    Paired all[kMost];
    u32 back = 0;       // how often the user came back
    u64 shown[3] = {};  // when Android's Bluetooth was opened last
    u64 opened = 0;     // when somebody opened the radio for the first time
};
Air& air() { return win32k::shared_state<Air>(win32k::SLOT_BLUETOOTH); }

bool bluetooth_on() {
    static const bool on = [] {
        const char* e = std::getenv("POCKETNT_BLUETOOTH");
        return e && *e == '1' && windows_mobile();
    }();
    return on;
}

// ---- the devices ----------------------------------------------------------------------------

constexpr Guid kAep = guid("a35996ab-11cf-4935-8b61-a6761081ecdf"), kAepStore = guid("3b2ce006-5e61-4fde-bab8-9b8aac9b26df"),
               kAepFirst = guid("e7c3fb29-caa7-4f47-8c8b-be59b330d4c5"), kBth = guid("2bd67d8b-8beb-48d5-87e0-6cda3428040a"),
               kRadio = guid("a92f26ca-eda7-4b1d-9db2-27b68aa5a2eb"), kClassOf = guid("5fbd34cd-561a-412e-ba98-478a6b0fef1d"),
               kContainer = guid("78c34fc8-104a-4aca-9ea4-524d52996e57"), kSetup = guid("3464f7a4-2444-40b1-980a-e0903cb6d912");
constexpr Key kName = {guid("b725f130-47ef-101a-a5f1-02608c9eebac"), 10}, kContainerId = {guid("8c7ed206-3f8a-4827-b3ab-ae9e1faefc6c"), 2},
              kDiscoverable = {guid("670245f9-6e25-4179-85c1-981c33b9d3b7"), 3};

template <typename T>
Property number(const Key& k, u32 type, T v) {
    Property p{k, type, std::vector<u8>(sizeof v)};
    std::memcpy(p.data.data(), &v, sizeof v);
    return p;
}
Property yes(const Key& k, bool v) { return number<u8>(k, kTypeBoolean, v ? 0xFF : 0); }
Property id(const Key& k, const Guid& g) { return {k, kTypeGuid, {g.b, g.b + 16}}; }
Property words(const Key& k, std::u16string s, bool list = false) {
    s.append(list ? 2 : 1, u'\0');
    const u8* b = reinterpret_cast<const u8*>(s.data());
    return {k, list ? kTypeStringList : kTypeString, {b, b + s.size() * 2}};
}

// 12:34:56:ab:cd:ef
std::u16string colons(u64 address) {
    char s[24];
    std::snprintf(s, sizeof s, "%02x:%02x:%02x:%02x:%02x:%02x", u32(address >> 40 & 0xFF), u32(address >> 32 & 0xFF), u32(address >> 24 & 0xFF),
                  u32(address >> 16 & 0xFF), u32(address >> 8 & 0xFF), u32(address & 0xFF));
    return widen(s);
}

// What a class of device is to Windows, whose icon it is, too: DafBthGetDeviceCategoryStringEx.
const char16_t* category(u32 cls) {
    const u32 minor = cls >> 2 & 0x3F;
    switch (cls >> 8 & 0x1F) {
        case 1:
            switch (minor) {
                case 1: return u"Computer.Desktop";
                case 2: return u"Computer.Server";
                case 3: return u"Computer.Laptop";
                case 4: case 5: return u"Computer.Handheld";
                case 6: return u"Other";
                default: return u"Computer";
            }
        case 2: return minor == 4 ? u"Network.Modem" : u"Communication.Phone";
        case 3: return u"Network";
        case 4:
            if (minor >= 1 && minor <= 3) return u"Communication.Headset.Bluetooth";
            if (minor == 4) return u"Audio.Microphone";
            if (minor == 5) return u"Audio.Speakers";
            if (minor == 6) return u"Audio.Headphone";
            if (minor >= 7 && minor <= 11) return u"Multimedia";
            if (minor == 12 || minor == 13) return u"Imaging.Camcorder";
            if (minor == 14) return u"Display.Monitor";
            if (minor == 15 || minor == 16) return u"Display";
            return u"Other";
        case 5:
            if (minor & 0x10) return u"Input.Keyboard";
            if (minor & 0x20) return u"Input.Mouse";
            return minor == 2 ? u"Input.Gaming" : u"Input";
        case 6:
            if (minor & 0x20) return u"PrintFax.Printer";
            if (minor & 0x10) return u"Imaging.Scanner";
            if (minor & 4) return u"Display";
            return minor & 8 ? u"Imaging.Camera" : u"Other";
        case 9:
            switch (minor) {
                case 1: return u"Health.BloodPressure";
                case 4: return u"Health.BloodGlucose";
                case 6: return u"Health.HeartRate";
                case 8: return u"Health.Pedometer";
                default: return u"Health";
            }
        default: return u"Other";
    }
}

// The same for the same device, in this session and the next ones.
Guid container_of(const Paired& d) {
    Guid g = guid("706e7462-7468-5000-8000-000000000000");
    for (int i = 0; i < 6; ++i) g.b[10 + i] = static_cast<u8>(d.address >> (40 - 8 * i));
    return g;
}

void describe(const Paired& d, std::vector<Held>& all) {
    // One with both is there once, as it is paired once; Windows names it for the way over which it was paired.
    const bool classic = d.kinds != 2;
    const std::u16string which = classic ? u"Bluetooth" : u"BluetoothLE", method = classic ? u"Bluetooth" : u"Bluetooth Low Energy";
    const std::u16string endpoint = which + u"#" + which + colons(kOwnAddress) + u"-" + colons(d.address);
    const std::u16string name = d.name[0] ? std::u16string(d.name) : u"Bluetooth " + colons(d.address), kind = category(d.cls);
    const Guid container = container_of(d);
    std::u16string plain = colons(d.address);
    std::erase(plain, u':');
    // BDIF_ADDRESS, COD, NAME, PAIRED, PERSONAL, CONNECTED, BR, LE, and of the last what is paired and connected
    const u32 flags = (d.name[0] ? 7 : 3) | (classic ? 0x4018 | (d.connected ? 0x20 : 0) : 0x438000 | (d.connected ? 0x1000000 : 0));
    all.push_back({Kind::Endpoint, endpoint, {
        words(kName, name),
        words({kAepFirst, 4}, name),                 // FriendlyName
        id({kAepFirst, 2}, container),               // ContainerId
        yes({kAepFirst, 3}, false),                  // IsAssociatable: it is paired
        words({kAepStore, 8}, endpoint),             // AepId
        id({kAepStore, 5}, classic ? kClassic : kLowEnergy),  // ProtocolId
        words({kAepStore, 2}, which),                // ProviderName
        yes({kAep, 16}, true),                       // IsAssociated
        yes({kAep, 7}, d.connected),                 // IsConnected
        yes({kAep, 9}, d.connected),                 // IsPresent: known only while it is connected
        words({kAep, 17}, kind, true),               // Category
        words({kAep, 11}, method, true),             // DiscoveryMethod
        words({kAep, 12}, colons(d.address)),        // DeviceAddress
        yes({kAep, 13}, true),                       // IsAuthenticated
        yes({kAep, 18}, true),                       // IsEncrypted
        words({kBth, 1}, plain),                     // DeviceAddress
        number({kBth, 3}, kTypeUint32, flags),       // DeviceFlags
        number({kBth, 10}, kTypeUint32, d.cls),      // ClassOfDevice
        number({kClassOf, 2}, kTypeUint32, d.cls >> 8 & 0x1F),
        number({kClassOf, 3}, kTypeUint32, d.cls >> 2 & 0x3F),
        number({kRadio, 1}, kTypeUint64, kOwnAddress),
        yes(kDiscoverable, false),
    }});
    const std::vector<Property> shown = {
        words(kName, name),
        id(kContainerId, container),
        yes({kContainer, 55}, d.connected),          // IsConnected
        yes({kContainer, 56}, true),                 // IsPaired
        yes({kContainer, 70}, false),                // IsLocalMachine
        yes({kContainer, 74}, false),                // IsNotInterestingForDisplay
        words({kContainer, 52}, method, true),       // DiscoveryMethod
        words({kContainer, 80}, endpoint, true),     // AssociationArray
        words({kContainer, 90}, kind, true),         // Category
        words({kContainer, 97}, kind),               // PrimaryCategory
        yes({kSetup, 3}, true),                      // UXReady
    };
    for (Kind k : {Kind::Container, Kind::ContainerShown}) all.push_back({k, widen(to_text(container)), shown});
}

// ---- the switch -----------------------------------------------------------------------------

// Only the user turns Android's Bluetooth on or off, in Android. The radio's answer waits until they have, or are back
// without having done it; RmSvc then shows the switch as it was. It does not wait for longer than a minute itself.
constexpr u64 kPatience = 50'000, kUnchanged = 5'000;  // ms; Android takes some seconds to turn it on

struct Wish {
    bool on = false;
    u32 back = 0;
    u64 until = 0;
};

void show_android(bool on) {
    const u64 now = win32k::now_ms();
    bool often;
    {
        UserGuard g;
        u64(&shown)[3] = air().shown;
        often = shown[2] && now - shown[2] < 60'000;
        if (!often) shown[2] = shown[1], shown[1] = shown[0], shown[0] = now;
        else ++air().back;  // as if the app had not opened it: a program must not keep the user there
    }
    PN_INFO("[bluetooth] the switch in Windows: %s", often ? "not again, there were three within a minute" : "Android's Bluetooth");
    if (!often) win32k::tell_display(on ? "H on" : "H off");
}

NTSTATUS set_state(Call& c, const std::shared_ptr<File>& f, bool on) {
    constexpr NTSTATUS kCancelled = 0xC0000120;
    if (!may_change_devices("the switch for Bluetooth")) return st::ACCESS_DENIED;
    auto wish = std::make_shared<Wish>();
    const bool front = settings_in_front();
    {
        UserGuard g;
        const Air& a = air();
        if (a.on == on) return complete_io(c, c.arg(1), c.arg(4), st::SUCCESS, 0), st::SUCCESS;
        *wish = {on, a.back, win32k::now_ms() + kPatience};
        // As Windows starts, it sets its switches as they were in the last session. That is nobody's wish.
        if (win32k::now_ms() - a.opened < 30'000 && !front) return kCancelled;
    }
    show_android(on);
    std::thread([w = std::weak_ptr<Wish>(wish)] {
        while (!w.expired()) {
            std::this_thread::sleep_for(std::chrono::milliseconds(500));
            retry_io();
        }
    }).detach();
    return submit_io(c, f, 0, [wish = std::move(wish)](NTSTATUS& s, u64& info, NTSTATUS end) {
        info = 0;
        if (end) return s = end, true;
        UserGuard g;
        const Air& a = air();
        if (a.on == wish->on) return s = st::SUCCESS, true;
        const u64 now = win32k::now_ms();
        if (a.back != wish->back) wish->back = a.back, wish->until = std::min(wish->until, now + kUnchanged);
        if (now < wish->until) return false;
        PN_INFO("[bluetooth] the user has left it as it was");
        return s = kCancelled, true;
    });
}

// BTH_LOCAL_RADIO_INFO, which has no gaps after its first part, a BTH_DEVICE_INFO.
#pragma pack(push, 1)
struct LocalInfo {
    u32 flags, zero;
    u64 address;
    u32 cls;
    char name[248];
    u32 gap;
    u32 radio_flags;
    u16 hci_revision;
    u8 hci_version;
    u64 features;
    u16 maker, lmp_revision;
    u8 lmp_version;
};
#pragma pack(pop)
static_assert(sizeof(LocalInfo) == 0x124 && offsetof(LocalInfo, radio_flags) == 0x110);

LocalInfo local_info() {
    LocalInfo i{};
    UserGuard g;
    const Air& a = air();
    i.flags = 7, i.address = kOwnAddress, i.cls = 0x5A020C;  // a smart phone
    std::memcpy(i.name, a.name, sizeof a.name);
    i.radio_flags = a.on ? 2 : 0;  // LOCAL_RADIO_CONNECTABLE. Nobody finds the phone: that is Android's business
    i.hci_version = i.lmp_version = kVersion, i.maker = 0xFFFF;
    return i;
}

std::string from_hex(const std::string& h) {
    std::string s;
    if (h == "-") return s;
    for (size_t i = 0; i + 2 <= h.size(); i += 2) s += static_cast<char>(std::strtoul(h.substr(i, 2).c_str(), nullptr, 16));
    return s;
}

}  // namespace

void bluetooth_init() {
    if (!bluetooth_on()) return;
    const std::vector<Property> of_radio = {words(kName, u"Bluetooth"), number({kRadio, 1}, kTypeUint64, kOwnAddress), number({kRadio, 6}, kTypeByte, kVersion)};
    announce(u"ROOT\\PNTBTH\\0000", of_radio, kBluetoothRadio, u"", {});
    announce(u"ROOT\\PNTBTH\\0001", of_radio, kSwitchable, u"", {});
}

bool bluetooth_line(const std::string& line) {
    if (line.size() < 3 || line[0] != 'H' || line[1] != ' ') return false;
    if (!bluetooth_on()) return true;
    if (line == "H back") {
        UserGuard g;
        ++air().back;
    } else {
        std::istringstream in(line.substr(2));
        int on = 0;
        std::string own;
        if (!(in >> on >> own)) return false;
        std::vector<Paired> now;
        std::string address, cls, name;
        for (int kinds, connected; now.size() < kMost && in >> address >> cls >> kinds >> connected >> name;) {
            Paired d;
            d.address = std::strtoull(address.c_str(), nullptr, 16) & 0xFFFFFFFFFFFF;
            d.cls = static_cast<u32>(std::strtoul(cls.c_str(), nullptr, 16)) & 0xFFFFFF;
            d.kinds = static_cast<u32>(kinds), d.connected = connected;
            const std::u16string text = widen(from_hex(name));
            std::copy_n(text.begin(), std::min(text.size(), std::size(d.name) - 1), d.name);
            if (std::none_of(now.begin(), now.end(), [&](const Paired& o) { return o.address == d.address; })) now.push_back(d);
        }
        bool turned;
        std::vector<Held> all;
        {
            UserGuard g;
            Air& a = air();
            turned = a.on != !!on;
            a.on = on, a.count = static_cast<u32>(now.size());
            std::copy(now.begin(), now.end(), a.all);
            std::memset(a.name, 0, sizeof a.name);
            const std::string text = from_hex(own);
            std::memcpy(a.name, text.data(), std::min(text.size(), sizeof a.name - 1));
        }
        for (const Paired& d : now) describe(d, all);
        hold(all);
        if (turned) tell_handles(kBluetoothRadio, kStateChanged);
        PN_INFO("[phone] Bluetooth is %s, with %zu devices", on ? "on" : "off", now.size());
    }
    phone().changed.notify_all();
    return true;
}

std::shared_ptr<File> bluetooth_open(const std::u16string& device) {
    if (device != u"PNTBTH" || !bluetooth_on()) return nullptr;
    auto f = make_fd_file(-1, false, Device::Bluetooth);
    attach_endpoint(*f, -1);
    UserGuard g;
    if (!air().opened) air().opened = win32k::now_ms();
    return f;
}

NTSTATUS bluetooth_ioctl(Call& c, const std::shared_ptr<File>& f, u32 code, u64 in, u32 in_len, u64 out, u32 out_len) {
    const auto answer = [&](const auto& v) -> NTSTATUS {
        if (out_len < sizeof v) return st::BUFFER_TOO_SMALL;
        if (!AddressSpace::get().readable(out, sizeof v)) return st::ACCESS_VIOLATION;
        std::memcpy(gp<void>(out), &v, sizeof v);
        complete_io(c, c.arg(1), c.arg(4), st::SUCCESS, sizeof v);
        return st::SUCCESS;
    };
    switch (code) {
        case kGetLocalInfo: return answer(local_info());
        case kGetState: {
            UserGuard g;
            return answer(air().on ? kOn : kOff);
        }
        case kSetState: {
            if (in_len < 4) return st::BUFFER_TOO_SMALL;
            if (!AddressSpace::get().readable(in, 4)) return st::ACCESS_VIOLATION;
            const u32 to = *gp<u32>(in);
            if (to != kIsOn && to != kOn && to != kOff) return st::INVALID_PARAMETER;
            return set_state(c, f, to != kOff);
        }
    }
    PN_REFUSED("[bluetooth] request 0x%x (%u, %u bytes) is not known", code, in_len, out_len);
    return st::INVALID_DEVICE_REQUEST;
}

}  // namespace pn
