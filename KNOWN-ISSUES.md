# Known issues

State of 0.8.0. "Tested" means virtual machines with Android 12 and 16 unless a phone is named.

## Will not work

- **Online services of Microsoft** that have been shut down for this Windows (including Microsoft Store downloads and sign-in;
  all 28 preinstalled Store apps open locally, and Word, Excel, and PowerPoint create and edit local documents offline as of 0.7.6,
  while OneNote and features requiring retired online endpoints still ask for sign-in and will not connect).
- **The Store page of WinDroid** that opens instead of Microsoft's has not been tried on a phone, nor have the apps in it, except for an older version of appLauncher. It shows
  each app's newest release for this phone, or says that there is none. It cannot start an app: that is in Windows' list of apps then. GitHub answers 60
  questions an hour for each internet address. If you want to see Microsoft's Store as it is, turn the page off in Settings > Files & Windows Apps.
- **Phones with memory pages of 16 KB.** Windows' programs are made for pages of 4 KB.
- **NFC**: not a goal.
- **Bluetooth** (Settings > System > *Show Bluetooth in Windows*, off at first) has not been tried on a phone. It only shows the devices that Android is paired with and
  Android's switch: new devices are paired in Android, and Windows programs cannot send data over Bluetooth. Android plays Windows' sound over headphones without it.

## Phones

- Almost all testing is done in virtual machines. A Galaxy S26 with Android 17 reaches Start; Camera+ failed there with 80004005 in
  0.7 and was repaired in 0.7.1, which has not been confirmed on that phone yet.
- **Android ends an app's child processes beyond 32**, and Windows with them. Turn on *Disable child process restrictions* in the
  developer options; the app leads there. Without it WinDroid keeps its processes few, and closes apps in the background sooner.
- Android 12, and some phones with 13, have no switch for that; it takes a command over adb, which the app shows.
- The picture is 1440x2560, the only size that this Windows has pictures for, and is scaled to the screen, with black borders. *Use native device
  resolution* (Settings → System) fills the screen; it is experimental, and some pages of Windows may look odd with it.

- **Start was one green area** on a phone with a Mali-G57 (not in a release). Faults of its driver are the cause as far as we can tell; WinDroid now tries out which way of drawing works there,
  which has not been tested on that phone. If none does, the processor draws Start. *Draw apps and DWM with the GPU* has no effect on such a phone.

## Windows

- **Calls and SMS** (Settings > System > *Use the phone in Windows*, off at first) have been tried on one phone only, where Windows crashed when it heard of the SIM card. That is repaired, but no call or message has gone
  through Windows yet. If Windows restarts again
  and again with it, turn it off. Windows' buttons for the speaker and the microphone do nothing during a call; those in the notification do. The phone and
  Windows may ring at the same time. There is no MMS.
- **Sound** starts with the second start of Windows; the app says so after the first setup. Recording works since 0.8.0; Android asks for
  the microphone when a program records for the first time, and without a yes the sound is silence.
- **Wi-Fi**: Windows' Wi-Fi page shows the phone's networks. Choosing one, or switching Wi-Fi, opens Android's own list, and Windows follows. This
  has been tested in a virtual machine only, not with real Wi-Fi.
- **Camera**: Camera+ takes pictures. Windows' own Camera does so in virtual machines and on a Pixel 10. On a Galaxy S26 with 0.7.9 both failed
  with `887a0004` when the GPU draws apps; the repair in 0.8.0 has not been confirmed on that phone yet. Video works since
  0.8.0, tested on a Pixel 10, and the phone encodes it: about 20 pictures a second at 1920x1080 there, and about 15 in the dark, where the phone's
  camera gives no more. Where the phone cannot encode a size, Windows does it in software, with about 5 to 10. Photos, File Explorer and
  Movies & TV play them since 0.8.0, and other H.264 videos; WMV does not play. Large videos are shown with 6 to 8 pictures a second on the
  Pixel, without falling behind, as Windows scales them in software. Windows' own stores a photo taken with the
  phone upright lying on its side, as Windows does not learn how the phone is held; Camera+ turns it. Windows' privacy switch for the camera stops
  ordinary apps, not ones that try to get around it.
- **The GPU draws Start** unless you turn that off, **and apps only if you turn it on** (Settings → System). Of phones only a Pixel 10 (PowerVR) was tested with it; if
  something looks wrong on yours, turn *Draw apps and DWM with the GPU* off, then *Draw Start with the GPU*, and please report it.
- **ARM32 programs** start slower than ARM64 ones (3.9 s against 1.1 s for the same small app) and take about three times the memory.
- **Vibration** has been tested in virtual machines, which have no motor: how strong it feels, and whether 35 ms is right for the navigation
  bar, only phones can show. A first version, with which everything vibrated for 35 ms, ran on a Nubia NX769J.
- **A setup that was cut off** is put back or completed at the next start. Afterwards two or three old link types
  (such as `ms-cortana:`) can be missing.
- Our own apps need Windows' **developer mode**, which WinDroid turns on once, after Windows' own apps are installed. If you turn it
  off in Settings, they do not open until it is on again.
- Settings → System → About → More info shows meaningless characters for MEID and IMEI: there is no modem to ask.
- File Explorer lists the marks of downloaded or shared files (`….jpg:Zone.Identifier`) as files of their own.
- Browser+ and native Microsoft Edge (EdgeHTML 15 / 15254) are as old as this Windows: modern web sites using newer JS/CSS features may render imperfectly or show grey squares for small icons.
- Windows' built-in Device Portal (`WebManagement.exe`) relies on the kernel-mode `http.sys` driver and is not started; use WinDroid's built-in **Web Device Portal** (in **Settings → Files & Windows Apps** or **File Transfer**) instead for LAN/localhost file transfer and app sideloading.
- SmartScreen of this Windows sends the addresses of opened web pages to Microsoft and has no switch.
- Every installation has the same machine identity and the same boot key for its account database.

## Reporting

Use the [bug form](../../issues/new?template=bug.yml). The log is in the app under *Settings → Logs*; it can hold names of files and
apps, so look through it before you attach it. Wishes have [a form of their own](../../issues/new?template=feature.yml); questions
go to [Discussions](../../discussions/categories/q-a).
