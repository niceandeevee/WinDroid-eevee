// The phone's calls and messages: what Android tells of them, what Windows has done with them, and what the virtual radio
// (nt/ril.cpp) says of both. Android does the work; Windows has its own Phone and Messaging on top, unchanged. It is there only
// if the app says so (POCKETNT_TELEPHONY=1: the user has switched it on, and Android has given the app its part).
//
// Lines from the app; texts are UTF-8 in hexadecimal digits, and - is none:
//   P <card 0|1> <0 no network, 1 at home, 2 roaming> <bars 0-5> <country> <operator> <name of the operator> <own number>
//   C {<id> <1 it came in, 2 it goes out> <state> <why> <number> <name>}...    all calls there are, and once those that ended
//        state: 2 goes out, 3 rings, 4 is on, 5 ended, 6 is held; why it ended: 0 it was over, 1 busy, 2 the network, 3 by the user
//   S in <key> <ms since 1970> <from> <text>    a message came. The app says it again at the next start, unless it hears S ack
//   S sent <token> <1 yes, 0 no>
// Lines to the app (win32k::tell_display):
//   C dial <id> <number>        the kernel has given the id, below 1000; those of calls that come in are the app's, from 1000
//   C emergency <number>        for Android's own dialler, never for a call of ours
//   C do <command> <id>         what the user did in Windows; the commands are RILMANAGECALLPARAMSCOMMAND
//   C tone <characters>, C tone+ <character>, C tone-
//   S text <token> <part of the text>, S send <token> <number>, S ack <key>
#pragma once
#include <string>
#include <vector>

#include "ril_wire.hpp"

namespace pn {

bool telephony_on();
void telephony_init();                      // in the session's first process, after wnf_init()
bool telephony_line(const std::string& line);  // in the session's host. False: not such a line

namespace ril {

// What the answers to Windows' questions are made of.
struct Line {
    bool card = false;
    u32 network = 0, bars = 0, country = 0;
    std::string op;          // two or three digits: "01" is another operator than "001"
    std::u16string name, number;
    std::string imsi() const;  // Android tells no app the card's own. This one has its operator, and nothing else of it
};
Line line();
Slots slots(const Line& l);
Card card(const Line& l);
Registration registration(const Line& l);
Signal signal(const Line& l);

// A handle of the device, of whatever process: what is new for it, one whole frame each time.
u64 new_listener(u64& seen);
bool next_news(u64 listener, u64& seen, const std::vector<u32>& wanted, std::vector<u8>& frame);
void listens(u64 listener, u32 code);  // it wants these from now on, and hears what is going on already

u32 new_call(const std::u16string& number);  // its id; 0: there are too many
void begin_call(u32 id);  // after Windows has the id: CellularAPI.dll ends its process if it hears of a call first
bool emergency_call(const std::u16string& number);
bool send_text(u64 listener, u64 context, const std::u16string& to, const std::u16string& text);
void message_taken(u32 id, bool well);

}  // namespace ril
}  // namespace pn
