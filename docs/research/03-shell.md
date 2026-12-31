# 03 Boot chain, Start and graphics composition

Scope: what has to run on 15254 ARM64, and in which order, from smss until Start appears and can launch SystemSettings; and how
composition is done. Method: sections 1-10 are static analysis (import tables, strings, public PDBs, disassembly, the 875 decoded
manifests); **section 11 is the M0 experiment, which really ran on the test virtual machine**. Where the experiment corrected
something in the earlier sections, the text has been changed there and marked "M0".

Marks: **[proven]** seen directly in the binaries or the registry; **[measured]** observed while M0 ran; **[inferred]** inferred
from evidence, not verified yet. Short forms of paths: `MC` = `microsoft.mobilecore.prod.mainos`, `MO` =
`Microsoft.MainOS.Production`, `PP` = `Microsoft.PRERELEASE_PROTECTED.MainOS`. Hexadecimal numbers are RVAs. Modules with a public
PDB are described by function name; for those without one (win32kbase, dwmcore, usermgr, ShellChrome and others) only the RVA is
given.

## 1. Conclusions

1. **The shell is inside dwm.exe.** The code of the status bar, the navigation bar, the task switcher and the launch of Start is
   all in MobileUI.dll, ShellChrome.dll and mobileshellcomponents.dll, which dwm.exe loads. Without dwm.exe there is no shell, so
   "no dwm, write our own compositor" cannot be the main path.
2. **Start is not a XAML application.** starthost.exe uses the Splash/UIX framework (UIXMobile, UIXRender) and is launched by the
   old Execution Manager with `app://{ProductID}/Start`; it is not an AppX. XAML and AppX are needed only when SystemSettings is
   launched.
3. **Recommended graphics design**: run dwm.exe, dwmcore and MobileUI as they are; do **not rewrite** the kernel half of
   DirectComposition, but map win32kbase.sys as code into user mode and **call only the DComp part of it**. The static closure has
   117 ntoskrnl/HAL imports (74 of them to be newly written); M0 really used 60 (37 of them among those 74). Windows, messages,
   input and D3DKMT are still implemented by the kernel derived from PocketNT.
4. **M0 has passed**: with an unmodified win32kbase.sys mapped in an ordinary arm64 Linux process, DComp commands submitted by
   hand become batches for DWM; this also holds when two or more processes share the session memory. The driver was not patched in
   any way. **A newly found limit**: when an application process gets SIGKILL in the middle of a driver call, the shared state is
   damaged, and recovering the locks alone is not enough (11.4). Details in section 11. The fallback (writing the marshalling of
   the 84 resource types ourselves) is not needed at present.

## 2. Boot chain

```
smss ─ csrss (session 0) ─ wininit ┬─ dwminit worker thread (waits for LSA, then for SCM phase 1, then for LaunchAppSvc)
                                   ├─ services.exe ─ svchost… (about 53 auto-start services)
                                   └─ lsass.exe
LaunchAppSvc ── CreateProcessInChamber ──> dwm.exe (DefApps account) = compositor + shell
UserManager  ──> sihost.exe (CoreUI NavigationServer)
MobileUI in dwm.exe ── app://…5602/Start ──> ExecManServer ──> StartHost.exe
```

| Step | Fact | Evidence |
|---|---|---|
| Number of sessions | The phone has only **session 0** and does not start winlogon | [proven] `Session Manager\NumberOfInitialSessions=1` (MO, overriding the 2 of MC); smss `SmpConfigureNumberInitialSessions` 0x13590 limits the value to 1..2; `wininit.exe` is the command of session 0, `winlogon.exe` is `SmscpDefaultCmd`. [inferred] So neither winlogon nor userinit will run |
| csrss | `ServerDll=basesrv,1 winsrv:UserServerDllInitialization,3 conkbd:ConServerDllInitialization,2` | [proven] `SubSystems\Windows`. The last one is conkbd, not the consrv/sxssrv of the desktop edition |
| wininit | First calls `DwmpCreateSessionProcess`, then `ExecSystemProcesses` 0xe688 starts services.exe and lsass.exe | [proven] disassembly |
| Conditions for starting dwm | `DwmpCreateSessionProcessWorker` 0x46b0: `WaitForLsa` (`Global\LSA_SUBSYSTEM_INITIALIZED`) → `IsMobileCore` → `StartLaunchAppService` 0x5760 (waits for `Global\SC_AutoStartPhase1Done`, starts `LaunchAppSvc`) → `CreateProcessInChamber("%SystemRoot%\system32\dwm.exe")` | [proven] dwminit.dll |
| A usable switch | `IsMobileCore` only checks whether the API set extension `ext-ms-onecore-appchromeapi` exists. If it does not, `CreateProcessAsUserW` is used instead and no chamber is needed | [proven] dwminit 0x3138. [inferred] Changing the API set is enough to go around all of the account and chamber machinery in the early stages |
| sihost | Started by the UserManager service, not by winlogon | [proven] `Winlogon\ShellInfrastructure=sihost.exe`, `UserMgrLaunchShell=0`; usermgr has `LaunchShellInfrastructureHost`. The file that `Shell=coreshellhost.exe` points to is **not** in the packages, and it is not started |

### 2.1 The four gates of the shell's start

MobileUI `DwmInitializeEngine` 0x6ae40 creates a thread, which enters `wWinMain` 0x31590:

| Order | Waits for | Published by | Evidence |
|---|---|---|---|
| 1 | `WNF_OS_CRITICAL_BOOT_SERVICES_READY` `41c61d22a3bc5075`, an infinite wait | StorSvc, which publishes 1 after `Global\SC_AutoStartComplete` is signalled | [proven] storsvc 0x4b370 → 0x4b288. **All auto-start services have to have finished starting or be disabled** |
| 2 | `WNF_UMGR_SIHOST_READY` `13810338a3bc0835`, an infinite wait; if `UMgrSetShellInformation` then fails, it calls FailFast | usermgr 0x953c0 | [proven] |
| 3 | `WNF_DEVM_PROVISIONING_COMPLETE` `0c900b29a3bc0875` | PhoneProvisioner.exe 0xb670, provengine | [proven] |
| 4 | OOBE state, `WNF_SHL_OOBE_PROCESS_COMPLETE` `418a063ea3bd4875`, `Software\Microsoft\Shell\Oobe` | oobeeng | [proven] the keys it reads; [inferred] presetting "completed" is enough to skip it |

The kernel itself can publish WNF, so each gate can first be opened artificially and the parts behind it debugged on their own.

After that: `SpSetCompositorMode` → `UIXMobile!RunApplication("res://MobileUIRes!Main.uix")` → `OnSystemUiLoaded` 0x31b40
(COM/WinRT activation, CoreUI session, NavigationServer) → `OnShellLoaded` 0x33970 (AppChrome, ShellChrome services) →
`Mediator::LaunchStart` 0x3afb0. `WNF_SHL_START_READY` `418a063ea3bc3875` means that Start is ready; more than twenty modules
refer to it. [proven]

### 2.2 Accounts and tokens

- Applications and the shell both use the account **DefApps**. [proven] Its SID `S-1-5-21-2702878673-795188819-444038987-2781` is
  hard-coded in pacmanserver, and this domain SID is also used in the registry, in `SecurityManager\Capabilities` and other
  places. When the image is assembled, the machine SID and the RID in the SAM must agree with it. [inferred]
- The account is created by AccountProvSvc on the first boot (`CreateUserAccounts->NetUserAdd`, `CreateBuiltInChamberProfiles`),
  which needs the SAM and LSA. [proven]
- Every native program has its own chamber (`SecurityManager\Applications\<name>`): the `ApplicationAccount` of both DWM and START
  is DefApps. The process is created by LaunchAppSvc with `NtCreateLowBoxToken` + `CreateProcessAsUserW`. [proven]
- PocketNT stores restricted tokens and security descriptors but does not check them, and AppContainer is not usable yet (its
  roadmap). [inferred] In the first stage the contents of the tokens have to be right, while the checks can all let everything
  through.

## 3. Services

The data comes from the decoded manifests: 175 Win32 services, 53 of them auto-start. `LSM`, `EventLog`, `PlugPlay` and `Themes`
have no service definition in the manifests. [proven] The third column is a recommendation and counts as [inferred].

| Service | Purpose | Recommendation |
|---|---|---|
| RpcEptMapper, RpcSs, DcomLaunch | COM/WinRT activation; needed as early as the shell's `OnSystemUiLoaded` | Required, run as they are |
| SamSs (lsass), ProfSvc, AccountProvSvc | Accounts, logon, profiles; more than ten services depend on AccountProvSvc | Required |
| UserManager | The session's user, starts sihost, gate 2 | Required |
| StorageSvc | LaunchAppSvc depends on it, gate 1 | Required; disk operations must be able to tolerate failure |
| LaunchAppSvc | Creates chamber processes, including dwm.exe | Required |
| CoreMessagingRegistrar | Every CoreMessaging endpoint has to register | Required |
| TaskSchedulerSvc, pacmanservice, execmanservice | Application database and launcher; execmanservice depends on pacmanservice, LaunchAppSvc and CoreMessagingRegistrar | Required (to launch Start) |
| BrokerInfrastructure, SystemEventsBroker, TimeBrokerSvc | Background tasks, PLM | Needed when AppX applications are launched |
| StateRepository, AppXSvc, tiledatamodelsvc | Package database, deployment, tiles; started on demand | Needed for tiles and AppX |
| InputService, FontCache | Keyboard and text input; font cache | Can be postponed |
| LicenseManager, TokenBroker | Licences, accounts | Not needed to get to Start; not changed, and nothing is answered in their place |
| Telephony, wireless, Bluetooth, audio, maps, push, diagnostics, update, test services (PhoneSvc, RILAdaptation, WlanSvc, WwanSvc, bthserv, DiagTrack, WSearch, TrustedInstaller, Sysmain, TestSirepSvc, debugregsvc and others) | No direct relation to Start | Set `Start=4`; ShellChrome imports PhoneOm and PhoneAudio, so it has to be confirmed that it does not FailFast when they are absent |

Note: since Android 12 the system kills applications with too many child processes (the default limit is 32). [inferred] The
svchost groups should stay merged (set `SvcHostSplitThresholdInKB` to a large value), and the number of processes should be
checked on a real phone as early as possible.

Rules for the values in manifests [proven]: when a value of the same name has several sources, `priority` decides; the default is
0, the defaults of MC mostly have `priority="-1"`, and MO overrides them with values that leave it out. Without this rule one gets
the wrong number of sessions, the wrong Shell and the wrong service groups. `REG_MULTI_SZ` also has `operationHint="replace"`;
without this mark the values are [inferred] merged by appending.

## 4. How Start is drawn

- `Programs/Start/starthost.exe` (32 KB) imports only `UIXMobile!RunApplication`, then dynamically loads `StartMenuInitialize` of
  StartMenu.dll. [proven]
- UIXRender.dll has two roles. [proven] It has `SpSetCompositorMode`/`SpInCompositorMode`, its ETW names include both `Splash_*`
  and `SplashCompositor_*`, it imports ALPC, and it dynamically loads d3d11, dxgi and dwrite. [inferred] The client (starthost)
  hands its visual tree over ALPC to the Splash compositor in dwm.exe, which draws it; the client itself does not touch the GPU.
- The Splash compositor sits on top of dwmcore. [proven] dwmmobile `InitializeDesktopCompositor(int, IDWMCoRenderEngine*)` 0x1bb0
  calls in turn: `DCompositionCreateDevice2` → `MilCompositionEngine_Initialize` → `MilConnection_CreateChannel` →
  `InitializeDesktopRenderTarget` (which includes `GenerateDesktopBackground` and `CDisjointTopology`, which creates a target per
  display) → `DwmKernelStartup`. So **the very first pixel of the shell already needs the DComp channel**.
- XAML applications. [proven] Windows.UI.Xaml dynamically loads `DCompositionCreateDevice3` of dcomp.dll and uses
  `Windows.UI.Composition.Compositor`. This is the same DComp protocol as the shell's, so no second path is needed.
- The final output is done by dwmcore with D3D11/DXGI/D2D, and a WARP branch exists (the string `UseHWDrawListEntriesOnWARP`).
  [proven]
- `mDWM.dll` (13 KB) exports the same DWM interface as MobileUI and calls only `MilCompositionEngine_Initialize`. [proven]
  [inferred] Pointing the API set `api-ms-win-composition-redirection-l1-1-0` at mdwm.dll instead of mobileui.dll gives a dwm
  without the shell.

### 4.1 System call coverage

win32u.dll has 411 calls in total. "Present" = PocketNT has a handler function of the same name; this **does not mean that its
semantics or structures fit 15254**. [proven]

| Class | Total | Present | | Module | Used | Present |
|---|---|---|---|---|---|---|
| NtDComposition* | 44 | 8 | | minuser | 115 | 14 |
| NtGdiDdDDI* | 174 | 43 | | dcomp | 28 | 10 |
| NtGdi* | 34 | 15 | | dwmcore | 39 | 2 |
| NtUser* | 66 | 16 | | ism | 8 | 0 |
| NtMIT* | 27 | 0 | | dwmmobile / Windows.UI / ShellChrome | 2 / 2 / 2 | 0 |
| NtRIM* | 19 | 0 | | d3d11 / dxgi (without D3DKMT) | 2 / 4 | 2 / 2 |
| Others (composition surfaces, input sinks, Token, Moderncore) | 47 | 4 | | **All the modules above** | **190** | **26** |

- **D3DKMT**: the 2 that WARP uses and the 1 that dwmcore uses are all present. d3d11 lacks 6 (`CheckMultiPlaneOverlaySupport3`,
  `PresentMultiPlaneOverlay3`, `GetMultiPlaneOverlayCaps`, `GetPostCompositionCaps`, `CheckSharedResourceAccess`,
  `SetHwProtectionTeardownRecovery`), dxgi lacks 5, and dwm.exe lacks `SetProcessSchedulingPriorityClass`. Most of them can be
  answered with "not supported". [proven] the list; [inferred] how to handle them
- Windows and messages are in MinUser.dll in user mode; there is no `NtUserCreateWindowEx` or `NtUserGetMessage`. Messages between
  threads go through CoreMessaging in the kernel (`NtMITCoreMsgK*`). Most of PocketNT's existing window code is of no use here.
  [proven] import tables; [inferred] the last sentence
- There is no win32kfull, uDWM, dwmapi or ApplicationFrameHost. [proven]

### 4.2 The DComp protocol of 15254 (win32kbase.sys, no PDB)

- `NtDCompositionProcessChannelBatchBuffer` 0x2f970 → command loop 0x31750, **20 opcodes** (jump table 0x31e6c). 26100, which
  PocketNT targets, has 24 with **different numbers**, so `dcomp.cpp` cannot be used directly. [proven]
- Opcodes (corrected by M0: the earlier names of 12, 13 and 14 were wrong, and 16-19 were not understood then). The names come
  from the functions in dcomp.dll's public PDB that emit the command [proven]; those marked * were really used in M0 [measured]:

  | Code | Meaning | Size | Code | Meaning | Size |
  |---|---|---|---|---|---|
  | 0* | nested user buffer {pointer, length} | 0x18 | 0xa | handle property | 0x18 |
  | 1* | create resource {id, type, shared or not} | 0x10 | 0xb | buffer property | 0x10+aligned length |
  | 2* | open shared resource {id, handle, type} | 0x18 | 0xc* | **reference property** {id, property, target id} | 0x10 |
  | 3* | release resource | 8 | 0xd | reference array property | 0x10+4n |
  | 4 | get animation time | 0x18 | 0xe | animation property | 0x10 |
  | 5 | capture pointer for interaction | 0x20 | 0xf | delete notification tag | 0x10 |
  | 6* | get shared handle (the driver writes it back to +8 of the command) | 0x10 | 0x10* | insert child visual {parent, child, above, reference} | 0x14 |
  | 7 | set callback id | 0xc | 0x11 | redirect mouse to window | 0x48 |
  | 8* | integer property | 0x18 | 0x12 | set input | unused |
  | 9* | float property | 0x10 | 0x13* | remove child visual | 0xc |

- Resource factory 0x33200: numbers 7..133, **84 valid types**, with one marshaller class each. [proven] M0 created and released
  them one by one, and exactly 84 succeeded. [measured]
- On the dwmcore side: 0xc3db8 is a dispatch function with up to 384 branches, 0xc0100 has 132 branches. The former dispatches the
  MIL commands: each command is {u32 size, u32 command 1..0x180, data}, and the size of every command is checked. [proven] The
  latter is [inferred] the resource factory.

## 5. Three designs

### 5.1 Numbers

| | Code | Imports needed |
|---|---|---|
| All of win32kbase.sys | 1.84 MB, .text 1.31 MB | ntoskrnl 416, HAL 2, watchdog 30, msrpc 11 and others, plus about 1350 extension names from win32kmin |
| All of win32kmin.sys | 164 KB | ntoskrnl 83, win32kbase 250 |
| The three win32k* files together | | ntoskrnl+HAL 429 without duplicates: 111 have a function of the same name in ntdll, 64 are Zw/Nt calls PocketNT already has, **254 have to be written** |
| Plus watchdog, dxgkrnl, dxgmms2, BasicRender, BasicDisplay | | 651, of which 423 have to be written |
| **DComp only** (call closure of 48 entry points) | 175 KB, 1277 function fragments | 137; of these ntoskrnl+HAL 117: 30 of the same name in ntdll, 13 Zw/Nt (PocketNT has them all), **74 have to be written** |
| DComp + composition surfaces + input sinks (78 entry points) | 226 KB | 167; ntoskrnl+HAL 132, **82 have to be written** |
| NtMIT + NtRIM (33 entry points) | 293 KB | 408, of which 205 from win32kmin |

The closure is computed from direct calls, taken addresses and vtables; indirect calls through registered callbacks may be missed
(in M0, 19 function fragments were outside the closure, but not one additional import turned up). The numbers really used at run
time are in 11.3.

### 5.2 Obstacles to running kernel code in user mode

| Question | Conclusion | Evidence |
|---|---|---|
| Privileged instructions | The code of win32kbase, win32kmin, dxgkrnl, dxgmms2, watchdog, BasicRender and BasicDisplay contains no EL1 register access, tlbi, at, ic/dc, hvc or smc; only win32kbase uses FPCR/FPSR | [proven] full disassembly |
| x18 (the KPCR in kernel mode) | Not really used inside functions; the matches are all data decoded by mistake | [proven] each one compared with .pdata; [measured] x18 pointed to an inaccessible page, which was never hit |
| `svc #3` | 75 places in win32kbase, 55 in win32kmin, all directly after a `ret`, so execution never falls into them; seccomp should still catch and report them | [proven] scan of all the code |
| EPROCESS/ETHREAD layout | Not needed. Objects are always accessed through `Ps*` and `Ke*` functions; no direct field access was seen on the return values of `KeGetCurrentThread` (289 places) and `PsGetCurrentProcess` (94 places) | [proven] the few instructions after each call site were examined; [measured] M0 put these addresses on inaccessible pages, and the code that ran never accessed them directly |
| W32PROCESS/W32THREAD | Microsoft's own structures, whose fields are read and written directly (+0xc, +0x118, +0x300). In the DComp closure 13 functions get the current W32PROCESS | [proven] It has to be allocated with the right size and `DCompositionProcessCallout` has to be called |
| Session space | `MmMapViewInSessionSpace` has only 2 calling functions in the DComp closure; PocketNT's session memory is mapped at the same address in every process | [proven] `session.cpp` `map_session`, `MAP_FIXED_NOREPLACE` |
| Sharing between several Linux processes | The image's .data and the kernel pool must be in shared memory at the same address; ERESOURCE, push locks and FastMutex need futexes that work across processes | [measured] sharing and locks work; **when a process is killed in the middle of a call, the locks can be recovered, the driver's data cannot** (11.4) |
| Attaching to another process | All of win32kbase has 8 uses of `KeStackAttachProcess`; 3 functions in the DComp closure: 0x1f7d8, 0x2d488, `NtDCompositionDuplicateSwapchainHandleToDwm`. `GetConnectionBatch` maps its view in dwm's own process and needs no attach. **But it does unmap views on behalf of other processes** (`MmUnmapViewOfSection` with the other side's EPROCESS), and the only way is to ask the other side to do that itself | [proven] call sites; [measured] both the attach in 0x2d488 and the unmapping across processes were reached |
| Exceptions | User memory is read under `__try`, the handler function is linked statically, and `RtlUnwindEx` and `RtlRaiseException` are imported | [proven] imports; [measured] it is enough to dispatch SIGSEGV for this image and unwind by .pdata; those two imports are not needed |

### 5.3 Comparison

| Design | Work | Risk | Verdict |
|---|---|---|---|
| a1: run dwm, write the kernel half ourselves | Large: marshalling of 84 resource types, 20 opcodes, batch and frame management; the format of the MIL commands has to be reverse engineered from both win32kbase and dwmcore | High: there is no PDB, and one wrong field can make dwmcore FailFast, which is hard to locate | Fallback |
| **a2: run dwm, use win32kbase's DComp code for the kernel half** | Small to medium: image loading, about 74-82 kernel functions, exception dispatch (M0 already has a working prototype) | Medium: M0 has ruled out the initialisation order and locks across processes; what remains is processes killed in the middle of a call (11.4) and paths reached only in real use by dwmcore/dcomp | **Recommended** |
| b: put all of win32kbase+win32kmin in user mode | Large: 254 kernel functions, plus object types, PnP, power, sessions, callbacks | High: input, PnP and the GDI driver all have to be in place before anything starts | Not for now. If we cannot manage to write MinUser/MIT ourselves, extend a2 piece by piece |
| b+: include dxgkrnl as well | Very large: 423 kernel functions, and a display driver is needed | Very high | Not done; use PocketNT's D3DKMT + WARP |
| c: no dwm, our own compositor interprets the batches | Medium | **Does not hold**: the shell is inside dwm.exe, and UIX connects directly to dwmcore's MIL channel | Kept only as a means of debugging a single XAML application |

Reasons for recommending a2: dwm.exe cannot be left out; both ends of the protocol use Microsoft's code of the same version, so
the format of the MIL commands does not have to be known; the check for obstacles found nothing that blocks it outright; the
interface is small and can be replaced or extended piece by piece.

wine-uwp can serve as supporting evidence: it, too, concluded that the native dcomp.dll needs a whole set of kernel composition
calls, and so rewrote `Windows.UI.Composition` in Wine instead. That way is not enough for this project, because the UIX shell
bypasses `Windows.UI.Composition`.

### 5.4 The first experiment that could overturn the recommendation (done, not overturned, see section 11)

A standalone arm64 executable that runs on the test virtual machine and does not need NT:

1. Map win32kbase.sys by the PE rules and fill in the 137 imports; every one that is not written prints its name and exits.
2. Call `DCompositionSessionInitialize` 0x1241a8 (whose closure has only 53 imports) and `DCompositionProcessCallout`.
3. `NtDCompositionCreateConnection` → `CreateDwmChannel`, `CreateChannel` → submit a hand-encoded "create resource + set property +
   release" → `CommitChannel` → `BeginFrame` → `GetConnectionBatch`.

- **Holds**: every step returns success, the batch taken out is not empty, and its contents change with the properties put in.
- **Overturned**: the initialisation requires the complete `DriverEntry`/`NtUserInitialize` to run first; or the imports really
  used are far more than 137; or the code reads the KPCR or the EPROCESS directly.
- Then repeat it with two processes and shared memory, to test the largest risk (data and locks across processes).

The second experiment: dwm.exe + mDWM + dwmcore + WARP draw one frame of a solid colour. It tests the other half of the
assumption: that dwmcore can output a picture on our kernel.

## 6. Launching SystemSettings

1. **Registration (first boot)**. [proven]
   - PhoneProvisioner processes `mxipcold_*.provxml` (61 files). Start is registered by the `AppMetadata` of
     `mxipcold_start_03.provxml`, which points to `StartHostPackMan.xml` (ProductID `{5B04B775-356B-4AA0-AAF8-6491FFEA5602}`).
   - AppPreInstaller processes `MPAP_*.provxml` (57 files). SystemSettings is registered by the `AppInstall/InboxPackage` of
     `MPAP_systemsettings_001.provxml`, which points to
     `C:\Windows\SystemApps\Microsoft.Windows.SystemSettings_cw5n1h2txyewy\AppxManifest.xml`.
   - The results are written to `PackageManager\pacman.edb` (ESE) and to the StateRepository.
   - [inferred] This should be done once, at build time or on the first run, and the databases kept, not repeated on every boot.
2. **Tapping the tile**: Start sends a navigation request through EmClient → ExecManServer; modernexecserver.dll handles modern
   applications. [inferred] From the import tables; the call path was not traced step by step.
3. **Creating the process**: ExecManServer imports `CreateProcessInChamberAsUser/Ex`, and LaunchAppSvc creates the AppContainer
   token with `NtCreateLowBoxToken`. [proven] imports
4. **The application**: `SystemSettings.Phone.exe` is a 5 MB native ARM64 XAML program (it imports wincorlib and does not use
   .NET); the only capability it declares is `internetClient`. [proven] It needs combase/RPCSS activation, RuntimeBroker.exe (its
   path is in ExecManServer), MrmCoreR to read resources.pri, and CoreMessaging.
5. **The window**: the CoreWindow is built by Windows.UI.dll on top of MinUser; there is no ApplicationFrameHost, and the status
   bar and navigation bar are drawn by the shell inside dwm. [proven] that the modules exist; [inferred] the division of work
6. **What cannot be copied**: the activation registration CLSID that wine-uwp uses on Win11 (`dea794e0-…`) is not found in the
   twinapi.appcore of 15254. [proven]

## 7. Existing knowledge that can be reused

- **PocketNT**: ALPC, WNF, jobs, named pipes, shared session memory and WARP exist; services, lsass and svchost can run as they
  are; csrss is replaced in place, there is no dwm, and sharing D3D11 textures across processes is not supported on the GPU path.
  Its target is 26100, so the TEB, the PEB and the system call structures have to be checked again for 15254.
- **wine-uwp** (26200, but the mechanisms are the same):
  - ALPC: `REPLY_MESSAGE`=0x1, `RELEASE_MESSAGE`=0x10000, `SYNC_REQUEST`=0x20000; a message sent to any server communication port
    goes into the queue of the **connection port**; CoreMessagingRegistrar requires that `NtAlpcImpersonateClientOfPort` leaves a
    real impersonation token, otherwise it refuses the connection.
  - A UI thread needs wait completion packets (`Nt*WaitCompletionPacket`) hooked up with the message queue.
  - `IActivatableApplication::Activate` has to be called from another thread, while the main thread blocks in
    `CoreApplication::Run`.
  - The order of the values in the token attribute `WIN://SYSAPPID` is: package full name, PRAID, package family name.
  - The .text VirtualSize of a `.winmd` can go beyond `SizeOfImage`; when mapping it, cut it off instead of refusing it.
- **megler-w10m** (a real phone with 15254.603): the kernel sets x18 to the TEB on every return to user mode, and a value that the
  user writes to x18 is not kept; TPIDR_EL0 is saved per thread, and the ntdll of 15254 does not touch it. The TLS of the Android
  side can therefore coexist with Windows code.

## 8. Milestones on the way to Start

| # | Contents | Observable check |
|---|---|---|
| M0 **passed** | Offline experiment with win32kbase's DComp (5.4), one process, then two | `GetConnectionBatch` returns a batch that is not empty, and its contents change with the input (section 11) |
| M1 | smss, csrss, wininit, services and lsass of 15254 run in session 0 | `Global\LSA_SUBSYSTEM_INITIALIZED` and `Global\SC_AutoStartComplete` are both set |
| M2 | RPCSS, DcomLaunch, CoreMessagingRegistrar; MinUser usable | One test program completes `CoCreateInstance`; another creates a window with MinUser and receives a message it posted itself |
| M3 | dwm.exe + mDWM + dwmcore + WARP | A solid colour frame from dwmcore appears in the framebuffer, and dwm runs for 60 seconds without a break |
| M4 | A dcomp.dll client: another process submits a visual with solid colour content | The framebuffer has the expected colour at the given position; the colour moves when the offset is changed |
| M5 | AccountProvSvc, UserManager, StorageSvc, LaunchAppSvc, sihost | DefApps is in the SAM; the three WNF states are published in order; sihost logs `NavigationServer Started` |
| M6 | Back to MobileUI (the real shell) | `OnSystemUiLoaded` and `OnShellLoaded` are called; the status bar and the navigation bar appear on the screen |
| M7 | Provisioning: the pacman and StateRepository databases | `…5602` can be found in pacman.edb, and SystemSettings in the StateRepository |
| M8 | **Start** | StartHost.exe runs, `WNF_SHL_START_READY` is published, the tiles are visible |
| M9 | Touch input (NtMIT/NtRIM) | Swiping Start scrolls it, and pressing and holding a tile gives feedback |
| M10 | Launching SystemSettings | The process has a lowbox token, the first frame of the Settings home page appears, and the Back button returns to Start |

M0 and M1-M2 can be done in parallel; the databases of M7 can be prepared in advance. Before M5, dwm can be started directly with
the API set switch of section 2.

## 9. The largest unknowns

1. ~~Hidden initialisation of the DComp code~~: answered by M0, only 3 global variables have to be set. The question that remains
   is whether the real dwmcore and dcomp.dll will reach code that was not covered (11.6).
2. **dwmcore's display output**: which kind of swap chain the desktop target uses on WARP, and how it reaches the display (the
   VidPn primary surface, or `PresentMultiPlaneOverlay3`), was not traced. M3 will answer it.
3. **MinUser and CoreMessaging in the kernel**: of 115 calls only 14 have an implementation of the same name; the `NtMITCoreMsgK*`
   protocol is not public. This may be the largest piece of work apart from a2. The fallback is to extend a2 to MIT/RIM, at the
   price of 408 imports, and win32kmin has to come along.
4. **Process death**: M0 showed that a process killed outside a call can be cleaned up completely, and that one killed in the
   middle of a call damages the shared state (11.4). This applies to every structure in the kernel that is shared between
   processes, not only to composition. dwm itself being killed and the composition session being restarted were not tested.
5. **Chambers and capability checks**: for what SecRuntime, KSecExt.sys and LaunchAppSvc require of the contents of tokens, only
   the imports and strings were looked at.
6. **Whether provisioning can run through on a user-mode kernel**: how much ESE, PhoneProvisioner and AppXSvc depend on was not
   quantified.
7. **ShellChrome's dependence on the telephony, audio and sensor services**: it has many imports; whether it degrades or calls
   FailFast when they are absent is unknown.

## 10. Tools and data

- The one-off scripts used for the analysis (reverse imports, call closure, WNF names against modules, system call gaps) were not
  put into the repository; the tools in regular use are in `kernel/tools`.
- Data sources: the 875 decoded manifests and the registry merged from them by `priority` (216,983 values, without updateos); both
  can be produced again with `crates/w10m-image`.
- No public PDB on msdl: win32kbase, dwmcore, CoreMessaging, CoreUIComponents, ntoskrnl, ShellChrome, StartMenu, MinUser, usermgr,
  ExecManServer, ISM, Windows.UI, twinapi.appcore. Available: dwm, dcomp, mDWM, dwminit, dwmmobile, MobileUI, UIXMobile,
  UIXRender, sihost, wininit, win32k, win32kmin, win32u.

## 11. The M0 experiment: running win32kbase's DComp code in user mode

The experiment is a standalone program (C++ with a little assembly, about 1140 lines, an ordinary arm64 program built with the
NDK) and is not in the repository; the usable parts of it have been moved into the kernel (`kernel/src/dcomp/`). **Result: passed.
The driver was not patched in any way.**

Environment: test virtual machine (Android 16, kernel 6.12, 4 KB pages, 6 cores, SELinux off, adb shell privileges). **It was not
run inside the app sandbox.**

### 11.1 How it was done

- The image is mapped at its preferred base 0x1c0000000; code and read-only sections (including the import table) are private to
  each process, writable sections (.data and others) come from the session memfd and are shared by the processes.
- The session memory is 256 MB, fixed at 0x1d0000000, and holds the kernel pool, objects, handle table, locks and per-thread
  records.
- EPROCESS and KTHREAD are fake addresses on inaccessible pages, and x18 points to an inaccessible page while driver code runs:
  any direct access raises SIGSEGV and its location is reported.
- All 1824 imports are bound; those not written print their name and the call stack as soon as they are called, and stop. Newly
  allocated pool memory is filled with 0xA5, and with 0xDD after it is freed.

### 11.2 Observed results [measured]

**One process (all 25 checks passed)**

- Input: create visuals 1 and 2; width of 2 = 320; relative offset X of 2 = 0.25; insert 2 under 1. The command batch taken out
  has 0x74 bytes in total:

  ```
  10 | 017 | 2, 1f              create 2, type 0x1f
  10 | 017 | 1, 1f              create 1
  14 | 03a | 1, 2, 0            insert 2 into 1, position 0
  1c | 02e | 2, 320.0, 0        size: two doubles
  24 | 02d | 2, 0.25, 0, …      relative offset: double
  ```
  Each line has size, command number and data. The sizes all agree with the values that dwmcore's dispatch function checks.
- Around it is a linked list node of 0x28 bytes {type, size, next, channel number, ...}: 5 opens a channel, 6 closes a channel, 7
  is commands, 8 is synchronisation; this agrees with the 5..8 that dwmcore's loop handles.
- The contents change with the input: when only the width is changed, the next batch has a single 02e; an integer property that
  does not change is not sent; an opacity of 7.0 is cut to 1.0; hiding becomes "remove child", showing becomes "insert"; 50
  commits arrive in order; a second channel does not interfere. The application's resource ids differ from the ids that DWM sees
  (5→3, 40→3); the driver maps them.
- The 84 resource types were created and released one by one, and the size of every command passes dwmcore's checks.
- Error handling: a resource that does not exist c0000022, invalid type or opcode c000000d, bad handle c0000008, type mismatch
  c0000024.
- Exceptions: 5 kinds of bad user pointer (inaccessible or read-only, including faults inside memcpy) were all turned into
  c0000005 by the driver's own `__try`, and no locks were left behind.
- After the teardown no pool blocks were left over (the 3 extra ones belong to the test program itself).

**Several processes (all 10 checks passed; every application is a fork+exec with a different address layout)**

- One application makes 500 commits, and the DWM process receives them all in order.
- Application 1 creates a shared target and gets its handle, which is duplicated to application 2; application 2 opens it and puts
  it into its own tree, and the commands of both halves reach DWM.
- An application creates a shared memory section (type 0x64), and the driver attaches to the DWM process and makes a handle of its
  own for it; with the handle in command 0x180, DWM read what the application had written.
- `CreateDwmChannel` called by an application is refused (c0000022); applications can create all 84 resource types.
- 4 processes with 8 threads in total commit at the same time while DWM takes frames: 24,000 commits in about 0.04-0.11 seconds,
  nothing lost or out of order. About 150,000 lock acquisitions, with about 800-2200 contentions between threads.

### 11.3 Numbers

| | Static count | At run time [measured] |
|---|---|---|
| Imports in total | 137 | **66** (session initialisation 22, minimal path 36, all of the single-process part 63) |
| Of these ntoskrnl+HAL | 117 | **60** |
| Of these "to be newly written" | 74 | **37** |
| Additional ones outside the closure | - | **0** |
| Function fragments | 1277 fragments, 175 KB | 341 fragments reached with one process, 322 of them inside the closure (about 55 KB, one third) |

109 imports were written for the experiment (108 of them in the closure). 29 in the closure were not written: 3 DWM thumbnail
extensions, a FastMutex pair, 6 Rtl string/atom table/bitmap functions, 5 for the registry, 2 for stack traces, `ZwOpenProcess`,
`ZwQueryInformationProcess`, `KeAddSystemServiceTable`, `SeExports` and others.

**Only 3 global variables have to be set in advance** (the rest are set by `DCompositionSessionInitialize` itself):

| Address | Contents | Normally set by | Value in the experiment |
|---|---|---|---|
| 0x162010 | Session number gSessionId | The DriverEntry side | 1 |
| 0x166af0 | W32UserProbeAddress | The DriverEntry side | 0x7fffffff0000; if it is not set, CommitChannel fails at 0x370fc |
| 0x167b78 | DWM's EPROCESS | `NtUserRegisterSessionPort` (0x71320) | The fake address of the DWM process |

In addition a W32PROCESS has to be allocated for every process (its size comes from the exported variable `W32ProcessSize`, its
first field is the EPROCESS), and then `DCompositionProcessCallout` has to be called; opening, closing and deleting composition
objects has to be forwarded to numbers 19, 20 and 21 of `W32CalloutDispatch`. On the phone the session number should be 0; the
experiment used 1, which [inferred] makes no difference.

**Direct accesses and privileged instructions**: KPCR (x18) 0 times, EPROCESS 0 times, KTHREAD 0 times, EL1 or privileged
instructions 0 times. Session space is used only through functions such as `MmMapViewInSessionSpace`.

### 11.4 Killed processes

A killed application is cleaned up by another thread in the DWM process: it recovers the locks, then calls
`DCompositionProcessCallout(w, 0)` and closes the handles. [measured]

| Where it was killed | What the application was doing | Count | Result |
|---|---|---|---|
| On return from a system call (what NT does) | Committing repeatedly | 91,500 | 0 failures, all channels and process objects released |
| Same | Repeatedly creating, sharing and releasing resources and channels | 34,000 | 0 failures; about once in every 20 times one batch object of 0x90 bytes too many, origin not investigated |
| At any instruction | Committing repeatedly | 162,000 | Everything kept running (the locks were all recovered), with leaks; in addition 1 crash, see below |
| At any instruction | Repeatedly creating, sharing and releasing | about 33,000 (49 rounds) | **29 rounds ended with a crash of the DWM process**, about once in every 1150 times |

- The crashes of the last row include: batch nodes that point to memory already unmapped, with contents of 0xA5 or 0xDD
  (uninitialised or already freed), and the driver itself reading a null pointer at 0x3bc08. The rounds without a crash also left
  channels that were never closed (DWM would go on showing the dead application for ever) and process objects that were not
  released.
- Type 0x27 may be owned by only one process at a time (0x8b0c8 records the owner). After its owner was killed in the middle of a
  call, other processes that created 0x27 and 0x2a always got c0000022.
- The 1 crash under "any instruction, committing repeatedly": the test program first incremented the queue's counter and then
  wrote the contents, so a kill between the two made it undo the wrong mapping. Killing it there on purpose gave the same crash;
  after the order was corrected it did not appear again in 34,500 times. [inferred] This was the cause; only inferred, because it
  was also rare before the correction.

**Conclusion** [inferred]: registering the locks held in each thread's record is enough to recover the locks, but the driver's
lists and counters may be only half changed, and that cannot be repaired from outside. What can be done:

1. Every thread records whether it is "in a kernel call right now" (`in_drv` in the experiment). If the mark is 0 when the process
   dies, clean up in the normal way; the first two rows of the table show that this is reliable.
2. If the mark is not 0, recover the locks and then restart the graphics session (dwm and the applications). Android usually kills
   idle processes in the background, and then the mark is almost always 0; one "change a property, process, commit" takes about 1
   microsecond, so even a foreground application with 60 frames per second spends far less than 1% of the time in a call.
3. If this later turns out not to be enough, move these calls into a session host process that is not killed on its own; the price
   is one process switch per call, and the data that user pointers point to has to be copied.

### 11.5 Problems cleared up during the experiment

Mistakes of the test program itself, to be avoided when it is ported into the kernel:

- The kernel handle table is global but was used with a lock of each process's own, so 4 processes creating channels at the same
  time failed now and then. With a dedicated lock, the same stress test went from 2 failed rounds out of 3 to 0.
- The cleanup thread must not be the composition thread itself, which may just be waiting for a lock the dead process holds. The
  cleanup thread must also have joined the session beforehand.
- The queue for unmapping across processes must have room for all the mappings of the other side; 64 entries overflow. When the
  other side does not enter the kernel for a long time, these mappings are not released, so the real implementation must be able
  to wake it up.
- Updates of shared structures have to be written in the order in which "a kill can only leak, never release too much": first take
  the reference and then register it, first write the contents and then increment the counter.

Behaviour of the driver itself:

- `NtDCompositionCreateConnection` **does not check its caller**. After an application had called it, DWM crashed at 0x20d08 when
  it took a frame. The kernel should stop processes other than DWM outside. [measured] the crash; [inferred] the cause is that the
  connection was initialised again
- When an application commits continuously without waiting, the batches pile up until the session memory (256 MB) is used up. The
  real implementation needs a quota per process.

### 11.6 What was not covered

- The real dwmcore.dll and dcomp.dll did not take part, both ends were written by hand; the commands were checked only by size,
  and whether dwmcore accepts their contents was not tested.
- 14 of the 48 entry points were used. Those not used include synchronisation objects, waiting for a channel, discarding a frame,
  frame statistics, pointer capture and DWM batch submission.
- Animations, composition surfaces and swap chains, input sinks, Token and thumbnails were not tested; of the 84 resource types
  only creation and release were tested, and properties only for 0x1f, 0x84 and 0x64.
- The security check when a shared object is opened: the driver generates a security descriptor, but the experiment did not
  perform the check.
- Reconnecting after dwm was killed, restarting the graphics session (which item 2 of 11.4 depends on), the app sandbox and
  SELinux, `__finally` and unwinding through several levels, and putting mappings into another process (never requested).

### 11.7 Verdict

- The recommendation stays: **adopt a2**. The two things most likely to overturn it (hidden initialisation, data and locks across
  processes) did not happen. a1 is only a local replacement in case a single resource type causes trouble. The problem of
  processes killed in the middle of a call would exist with a1 too: it comes whenever application processes change the shared
  state directly.
- What can be used directly when this moves into the kernel: image loading (`pe.cpp`), exception dispatch (`seh.cpp`), import
  thunks (`thunk.S`, `drv.cpp`), locks and recovery (`ntos.cpp`, `session.cpp`). What has to be exchanged: objects, handles,
  events, sections and tokens, which connect to the kernel's existing implementations instead; the pool can be kept.
- Remaining work: (1) connecting the parts above; (2) the 29 imports not written, added in the order in which they are reached;
  (3) the 30 entry points of composition surfaces and input sinks (statically 8 more functions to write); (4) connecting the
  notification of process death to the kernel's process management, with the mark of 11.4 and the restart of the graphics session;
  (5) the security check when a shared object is opened (can let everything through at first); (6) the entry check for processes
  other than DWM and the memory quota per process; (7) unwinding of `__finally`.
- The next experiment that can overturn the recommendation is M3: the real dwmcore takes batches through this code and draws a
  frame.
