#include "phone.hpp"

#include <cstdio>
#include <cstring>

#include "log.hpp"
#include "nt/bluetooth.hpp"
#include "nt/motion.hpp"
#include "nt/power.hpp"
#include "nt/telephony.hpp"
#include "nt/wifi.hpp"

namespace pn {

bool phone_line(const std::string& line) {
    if (telephony_line(line) || bluetooth_line(line)) return true;  // it logs what may be said of it
    if (line.size() < 2 || line[1] != ' ') return false;
    const char* text = line.c_str() + 2;
    Phone& p = phone();
    switch (line[0]) {
        case 'M':
            motion_line(line);
            return true;
        case 'B': {
            i32 percent, plugged, charging;
            if (std::sscanf(text, "%d %d %d", &percent, &plugged, &charging) == 3) power_battery(percent, plugged, charging);
            return true;
        }
        case 'N': {
            win32k::UserGuard g;
            if (line.size() - 2 >= sizeof p.network_line || std::strcmp(p.network_line, text) == 0) return true;
            wifi_new_network(p.network_line, text);
            std::strcpy(p.network_line, text);
            ++p.network;
            break;
        }
        case 'Z': {
            win32k::UserGuard g;
            if (line.size() - 2 >= sizeof p.place) return true;
            std::strcpy(p.place, text);
            ++p.zone;
            break;
        }
        case 'W':  // it logs what may be said of it
            if (wifi_line(text)) p.changed.notify_all();
            return true;
        default: return false;
    }
    PN_INFO("[phone] %s", line.c_str());
    p.changed.notify_all();
    return true;
}

}  // namespace pn
