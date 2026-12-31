// The phone's Bluetooth as Windows sees it: what Android is paired with, and the switch. Android does the work; it plays Windows'
// sound over a paired headset whether this is there or not. It is there only if the app says so (POCKETNT_BLUETOOTH=1: the user
// has switched it on, and lets the app know the devices).
//
// Lines from the app; names are UTF-8 in hexadecimal digits, and - is none:
//   H <on 0|1> <the phone's name> {<address> <class> <1 classic, 2 low energy, 3 both> <connected 0|1> <name>}...
//        the address without colons and the class of device, both in hexadecimal digits
//   H back               the user is no longer in Android's Bluetooth, or it was not opened
// Lines to the app (win32k::tell_display):
//   H on, H off          the switch in Windows: only the user can turn it, in Android
#pragma once
#include <memory>
#include <string>

#include "../file.hpp"
#include "../syscall.hpp"
#include "devices.hpp"

namespace pn {

constexpr devices::Guid kBluetoothRadio = devices::guid("0850302a-b344-4fda-9be9-90576b8d46f0");  // GUID_BTHPORT_DEVICE_INTERFACE

void bluetooth_init();                       // in the session's first process, when the registry is there
bool bluetooth_line(const std::string& line);  // in the session's host. False: not such a line

std::shared_ptr<File> bluetooth_open(const std::u16string& device);  // \Device\PntBth. Null: not such a device
NTSTATUS bluetooth_ioctl(Call& c, const std::shared_ptr<File>& f, u32 code, u64 in, u32 in_len, u64 out, u32 out_len);

}  // namespace pn
