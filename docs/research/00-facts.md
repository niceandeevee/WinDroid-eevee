# 00 Verified facts and environment

## Goal
WinDroid is an ordinary Android app (no root, no virtual machine, no CPU emulation for ARM64 code) that starts unmodified Windows
10 Mobile ARM64 10.0.15254, gets to Start and runs the built-in UWP apps. For personal study and research only. The kernel layer
is adapted from PocketNT (a user-mode NT kernel plus win32k) and fitted to 15254.

## Folders
- Code: `kernel/` (C++, derived from PocketNT), `crates/` (Rust), `app/` (Kotlin), `apps/` (Windows apps written for this
  project), `provision/` (does the first start in advance, see 06). Documents: `docs/`.
- `work/`: inputs and outputs of the builds, not in the repository. `work/features/` holds the feature lists (`*FM.xml` from
  `DeviceImaging`); `work/cabs/<package name>/` the unpacked system packages, one folder for each cab (10,904 files, 2.9 GB); for
  `work/rootfs`, `work/build`, `work/pack` and `work/symbols` see the individual notes.

## The system packages (15254.0)
- They are not an image that can be started directly, but 347 CBS/SPKG cabs; the rootfs and the registry hives have to be put
  together by us.
- `<file name= cabpath= hash=>` in `update.mum` gives the target path of every file. All 875 `.manifest` files are `DCM\x01`+PA30
  delta-compressed; the base file is in the resources of wcp.dll. The registry keys are in these manifests.
- Core packages: `microsoft.mobilecore.prod.mainos` (1.58 GB, ARM64 System32 + ARM32 SysArm32), `Microsoft.MainOS.Production`.
- Native ARM64: `Programs/Start/starthost.exe`, SystemSettings, SearchUI (Cortana), LockApp, FileExplorer, FilePicker,
  dwm, sihost, csrss, services, lsass, svchost, RuntimeBroker, WWAHost, CloudExperienceHost, oobe.
- ARM32 only (Thumb-2): all `*.guest` packages: Calculator, Alarms, Edge, Store, Photos, Maps, Office, XNA, Silverlight, and some
  CPL settings pages.
- Screen resources: Res_1440x2560; language en-US.

## Test environment (Android 16 virtual machine, kernel 6.12, host Apple M4)
- Measured: 4K pages; 39-bit VA (mmap works up to 2^38, fails from 2^39 on); low addresses from 0x10000 on and 0x7ffe0000 can be
  mapped; anonymous RWX mappings work; seccomp TRAP works, and `x18` survives the trap; `mrs pmccntr_el0` → SIGILL (can be
  handled); `cntvct_el0` is readable (24 MHz); `brk` → SIGTRAP.
- **No AArch32**: ID_AA64PFR0.EL0=1, a 32-bit ELF reports not executable. ARM32 code cannot run natively in this virtual machine.
- SELinux is Disabled, and adb shell has wider permissions than an app: every conclusion that depends on permissions says whether
  it was verified inside the app sandbox.
- The virtual machine's GPU is angle (software or translated), so WARP is used first.

## Decisions
- **ARM32 apps run with instruction translation**, because neither the CPU of the test environment nor those of new phones have
  AArch32. Start and all ARM64 code must run natively. For the design see `04-arm32.md`.
