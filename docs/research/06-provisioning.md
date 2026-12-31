# 06 First-boot provisioning (M7)

Scope: how Start, Settings, the built-in applications and the framework packages get registered on the first boot of 15254 ARM64,
who starts these steps, and what they need; how it continues after an interruption; the number of processes. Principle: the
databases are written only by Microsoft's own code; not a single row is written by hand, Microsoft's files are not changed, and no
root certificate is added.

Marks: **[measured]** seen while running on the virtual machine; **[proven]** seen directly in the binaries, the registry or the
manifests; **[inferred]** inferred from evidence, not verified. Hexadecimal numbers are RVAs. For single measurements the count is
given; where nothing is said, the same thing was seen at least twice.

## 1. Conclusions

1. **The system registers everything itself, no database has to be written by hand.** [measured] After the first boot pacman has
   53 applications (including Start); after AppPreInstaller has processed the 47 `MPAP_*.provxml` files, the StateRepository has
   133 packages, 91 applications and 38 default tiles, Settings (`2a4e62d8-8809-4787-89f8-69d0f01654fb`) among them.
2. **Registering framework packages and ARM32 application packages does not require running ARM32 code.** See 3.3.
3. **Six packages are not registered**, all with `0x800B010A` (the certificate chain does not reach a trusted root):
   CloudExperienceHost, AAD.BrokerPlugin, MiracastView, DevicesFlow, MicrosoftEdge, PrintDialog. It was decided to leave it like
   that; the reasons are in section 5. This holds only while developer mode is off, so developer mode may be turned on only after
   AppPreInstaller has finished (end of section 5).
4. **After an interruption it completes by itself.** [measured] All processes were killed 8 times in the middle of the
   installation, and after the second boot there were 133 packages and 91 applications every time (6.3). Windows starts again from
   the first file.
5. **The installation takes about 70-100 seconds, does not use the network**, and is not affected by memory use either (6.4-6.6).
6. **Store applications have no licence and cannot be launched**; their registration is not affected (section 4).
7. **The number of processes of a normal boot meets the target**: peak 24, 20 once stable (without the shell's applications), at
   that time without any svchost group merged. Since 2026-12-27 three groups are merged, see 7.4.

## 2. The flow

### 2.1 Start and the other native applications (pacman)

```
StorSvc publishes WNF 41c61d22a3bc5075 (critical services ready)
 └ TaskSchedulerSvc, task {0DBA98E3-25D0-4216-AE1C-453FF88A277D}
    └ LaunchAppSvc ─ chamber of its own (lowbox token) ─> PhoneProvisioner.exe
       └ mxipcold_*.provxml ─ CSPs of configmanager2 ─> pacmanserver (StartHostPackMan.xml and others) + tiledatamodelsvc
          └ publishes WNF_DEVM_PROVISIONING_COMPLETE 0c900b29a3bc0875, writes ColdBootDone=1
```

- [measured] On a clean drive it is done after about 12-14 seconds.
- [measured] PhoneProvisioner's exit code is `0x80070002`, but the provisioning is complete and the completion state has been
  published. [inferred] The reason is that several files mentioned in the provxml files are not in any package
  (`SoftAPPackMan.xml`, `SpeechCPL.xml`, `ZunePackMan.xml`, `NocenterSettingsPackMan.xml`); this was not confirmed one by one.
- We do not have to start PhoneProvisioner ourselves, the system's scheduled task starts it.

### 2.2 Settings and the other AppX packages

```
oobe.exe (oobeeng.dll) ─ CreateProcessInChamber ─> AppPreInstaller.exe
 └ every MPAP_*_*.provxml: DMProcessConfigXML ─> AppInstallCSP.dll ─> AppXSvc (wsappx)
    ├ StateRepository (Machine, Deployment)
    ├ tiles: tiledatamodelsvc (vedatamodel.edb)
    ├ licences (section 4)
    └ firewall rules: MpsSvc ─> BFE ─> the kernel's WFP
```

**Installation order** [proven] [measured]: by directory, and by file name inside a directory. AppPreInstaller decides the order;
it was not changed. The counts are those of `core`, 47 in total; `full` has 6 more in the last directory (Docking,
WindowsFeedbackHub, OneDrive and three MSN ones), 53 in total; nothing has been tested with `full` yet.

| Directory | Count |
|---|---|
| `Programs\CommonFiles\Provisioning\Framework\Microsoft` | 1 (VCLibs.120.Phone) |
| `Programs\CommonFiles\Provisioning\Microsoft`, `\OEM` | 5 + 2 |
| `Windows\System32\Provisioning\Microsoft` | 4 |
| `Windows\SysArm32\Provisioning\Microsoft` | 35 |

**Settings is the last one** (`SysArm32\…\MPAP_systemsettings_001.provxml`). The other .NET Native and VCLibs framework packages
have been registered by the system before them.

**Exit code** [proven] [measured]: when a file fails, AppPreInstaller stops at that file (0x7728) and returns its error. A failed
registration of a single package does **not** count as a failure of the file, and the files after those six packages are processed
as usual. When everything has been processed, it returns `0x80070002` on this image, because after the loop it opens
`HKLM\Software\Microsoft\ADC`, and that key does not exist.

**End mark** [proven]: when it ends, AppPreInstaller publishes the WNF state `11900b29a3bc5875` with a 4-byte result code as data,
on success and on failure alike. oobeeng only waits for the process to end and **does not look at the exit code** (29d08).

## 3. Results of the registration

### 3.1 How it was checked
Two methods, with the same result:

1. **Microsoft's own interface** [measured]: the guest program `provision/guest/apps.c` asks pacmanserver over COM
   (`IPMEnumerationManager`) during the second boot after the installation. It lists 89 products, identical one by one to the 89
   rows of the database table `Xap` (compared by product ID), with Start and Settings among them, state 1; only Skype has state
   10, for the reason see 3.3. The difference between 89 and 91: some packages have two applications, and products are counted by
   package.
2. **Copies of the databases**: `provision/report.py` and a comparison table by table, used for the numbers of packages,
   applications and tiles below.

### 3.2 What is registered
[measured] The StateRepository after one complete installation (the same in several runs):

| Kind | Count | Registered by |
|---|---|---|
| Native applications (PackageType 16), including Start | 53 | PhoneProvisioner ─> pacmanserver |
| Main packages (1) | 36 | AppPreInstaller ─> AppXSvc |
| Framework packages (2) | 7 | Same |
| Resource packages (4), bundles (8) | 12, 25 | Same, together with the main package |

In total 133 packages, 91 applications (43 package families), 38 default tiles. Every package has `DeploymentState` 2 and
`PackageStatus` 0.

| Settings and framework packages | State | Signature origin |
|---|---|---|
| `2a4e62d8-8809-4787-89f8-69d0f01654fb` 10.0.15254.0 (Settings) | 2 / 0, 1 application, 1 tile | 3 (system) |
| `Microsoft.VCLibs.120.00.Phone` 12.0.30113.0 arm | 2 / 0 | 2 (Store) |
| `Microsoft.VCLibs.140.00` 14.0.24123.0 arm | 2 / 0 | 2 |
| `Microsoft.NET.Native.Framework.1.1` 1.0.23115.0, `1.3` 1.3.24201.0 arm | 2 / 0 | 2 |
| `Microsoft.NET.Native.Runtime.1.1` 1.1.23118.0, `1.3` 1.3.23901.0, `1.4` 1.4.24201.0 arm | 2 / 0 | 2 |

The complete table is printed by `python3 -I provision/report.py C-drive StateRepository-Machine.srd`.

### 3.3 ARM32 packages
[measured] The 7 framework packages and most of the main packages are ARM32 (`arm`). The processes started while they are
registered are all ARM64 system programs (svchost, ByteCodeGenerator, DllHost and others, all in `System32` or `Programs`); there
is no WOW64 in the log, and no ARM32 image either. **So the registration does not require running ARM32 code.**

The exception is a step **after** the registration, which concerns only Windows Phone 8 packages (in this image, Skype):
DeploymentExt.dll wants to run the ARM32 `mdilbinder.exe`. Earlier kernels did not report support for ARM32 (system information
class 0xB5), so it looked for the program in `SysWOW64` and failed, and Skype stayed "Pending" in the list [measured]. Since the
kernel reports support for ARM32, `SysArm32\mdilbinder.exe` runs and ends with 0, and Skype is no longer "Pending" [measured]. But
that was on a debugging drive on which oobe was already marked as completed, with AppPreInstaller started as SYSTEM by a script.
**In the user's first boot it does not run**: it does not appear once in 35 logs of oobe starting the installer, and
`AppRepository\Packages\…Skype…\TempNI` is empty after it has been created [measured]. The reason is a rule of Microsoft's
(AppInstallCSP.dll 9fef8, `CheckDeferMdilBind`) [proven]: while the first-time setup is not completed (the WNF state
`418a063ea3bc3875` has no value), only applications pinned to Start are bound at once, and the others are deferred; the deferred
ones are done later by `BindDeferredMdilBinaries` of pacmanserver.dll. [inferred] It is the same on the phone. That later moment
comes after the licence page, and that page is left to the user, so it was not observed. Skype is a Store application without a
licence, so [inferred] it still cannot be launched; this was not tried separately.

## 4. Licences of Store applications

Applications that come from the Store need a licence when they are launched, and only Microsoft's Store can give one. WinDroid
does not go around this: it does not change Microsoft's files, does not extract keys, does not forge licences, and the kernel
answers class 0x86 of `NtQuerySystemInformation` with "not supported". So 26 Store applications can be registered but not launched
(`0xC03F6508`); the applications that belong to the system (10 of them, such as Settings, Cortana and LockApp) and the framework
packages need no licence. The licence files that Microsoft shipped with the applications stay in the image as they are and are not
modified.

### 4.1 Console programs during the installation
- `ByteCodeGenerator.exe` (11 times per installation), `hubtilerestorehost.exe` and others are console programs. [measured] They
  all used to end with `0xC0000142`, and the registration went on as usual. That was an error of our kernel, not the behaviour of
  the phone: the phone has no conhost.exe, the console is in csrss ([02-kernel.md](02-kernel.md) section 20). Since the correction
  they all end with 0.
- The `0x8000FFFF` seen earlier has a different cause, see 6.4. ByteCodeGenerator only precompiles JavaScript; [inferred] when it
  fails, the first launch of the application is somewhat slower.

### 4.2 `signed.tsv` must be published with the image
Some system services work only in a protected process (DESIGN.md 3.7b). [measured] When `signed.tsv` is not beside the drive, the
kernel starts processes without protection, such services stop right after they start, AppXSvc, which registers the applications,
waits for them all the time (it had not ended after 290 seconds), and so PhoneProvisioner keeps waiting as well: **the first boot
never completes**.

## 5. The six packages and the code integrity options (0x67)

**Decision: the kernel goes on answering 0 to `NtQuerySystemInformation` 0x67, `MS_CODEINTEGRITY_TEST` does not go into the image,
and the six packages stay unregistered.** The rule is to look at the boot configuration, and the boot configuration does not turn
on test signing or flight signing. Reasons:

- [proven] The BCD of the EFIESP has no `16000049` (testsigning), `1600007e` (flightsigning) or `16000048` (nointegritychecks);
  none of the 875 manifests sets them either.
- [proven] In the whole build, ci.dll exists only in `Microsoft.MS_CODEINTEGRITY_TEST.MSN.{MainOS,UpdateOS}`, and it is a test
  version: it reports flight signing without looking at the boot entries, and it also makes wintrust accept Microsoft's test root
  certificates. We do not want this result, so the image does not contain it, and the kernel does not answer like it either.

**Do the basic functions need these six packages** [proven] (the package names and `ms-cxh:` addresses were searched for in all
programs; the operations were not verified one by one):

| Program | Where they are used |
|---|---|
| oobe (oobeeng.dll) | CloudExperienceHost only for a test page (`ms-cxh://test`) and the retail demo (`ms-cxh://FRXRDXMOB`) |
| Start (SharedStartModel, startuiwinrthelpers) | The six packages appear only in lists by application ID; there are no addresses that open them |
| Settings | Connecting a work account and the PIN (SignInOptions_Mobile, UserAccount, WorkAccess); `MOSETMSALOCAL` for a Microsoft account and `MSAPINRESET` for resetting the PIN; the retail demo on the "About" page |
| Shell | DevicesFlow: the flyout for connecting devices (ShellChrome); PrintDialog: printing; MicrosoftEdge: opening web links |

So the basic functions of oobe, Start and Settings do not need CloudExperienceHost or AAD.BrokerPlugin; what is missing is work
(AAD) accounts, the two steps above for Microsoft accounts, the browser, printing and casting the screen.

Not verified: what the retail version of ci.dll would report (it is not available here).

**Developer mode changes this result** [measured, 2026-12-27]: first boots of the same 0.7 trial image, with only
`AllowDevelopmentWithoutDevLicense` changed.

| Value | Result |
|---|---|
| 1 (as it was in the trial image then) | Not a single `0x800B010A`; AAD.BrokerPlugin was registered successfully, the other five failed later with `0x800413A0` (the windows.repositoryExtension extension cannot be registered) |
| 0 | `0x800B010A` appeared again, 133 packages, exactly the same as in a normal installation |

So the image must not carry this value, not even as 0 (0 means that the user turned it off); `setup.exe` turns it on after
Windows' own part has been installed, and `w10m-image verify` fails when it finds the value in the image. This was tested once
with such an image (0.7, `setup.exe` 1.3.2), with the installation interrupted at the tile of Settings [measured]: after the
interruption 133 packages and 12 times `0x800B010A`; the next boot first added Settings while the mode was still off, then turned
the mode on, then registered our six applications, 139 packages in total, and none of the six refused ones was among them. Not
known yet: if the installer runs once more after a complete installation, when the mode is already on, whether one of the six
packages would get registered (AAD.BrokerPlugin very likely would; this is a deduction). That order did not occur in the test
above: oobe had recorded the end of the installation before the mode was turned on, and the two boots after that did not start the
installer again.

## 6. Interruption and the second boot

### 6.1 What Windows does
[proven] AppPreInstaller itself does not record how far it got; the record is kept by oobe (oobeeng.dll 2a860,
`ConnectToAppInstallerThread`):
1. `AppInstallerCompleted` in `HKLM\SOFTWARE\Microsoft\Shell\OOBE` is not 0: it starts nothing.
2. Otherwise, if the installer is running (mutex `PACMAN_PREINSTALLER_NAMED_MUTEX`), it waits for it; if the end state (2.2) is 0,
   this counts as completed; in all other cases it starts the installer.
3. After the installer has ended, oobe writes `AppInstallerCompleted`=1 and **does not look at the exit code**. [measured] Both
   drives on which the shell had run have this value.

[measured] oobe starts the installer about 11 to 14 seconds after "next" is pressed on the region page (twice), and never on the
welcome page. After an interruption oobe goes back to the licence page and starts the installer again only 2 seconds after its own
start (tested only once).

So **it runs again only if the first installation was interrupted**, starting again from the first file, and packages already
registered pass quickly. A phone on which oobe is not completed yet but the installation has ended does not install again.

### 6.2 `0x86000005`: registry links (corrected)
- [measured] What was seen: on the second boot AppPreInstaller returned `0x86000005` at the very first file. This has **nothing to
  do with the interruption**; it was the same after a complete first installation.
- Cause: `HKU\<SID>\Software\Classes` is a link to `HKU\<SID>_Classes`. The kernel's journal did not record that "this key is a
  link", so only the process that had created it knew. Other processes created subkeys under the link itself; these became
  volatile keys and disappeared at shutdown, 70 `AppContainer\Mappings` keys among them. After that profapi (ordinal 104) returned
  `0x80070002`, which configmanager2 turned into `0x86000005` ("a command failed").
- [measured] After the correction (`registry.cpp`, test `link`): the second run processes all files, 91 applications.
- On a drive that was first booted with an old kernel the lost keys do not come back by themselves [inferred]; test with a new
  drive.

### 6.3 All processes killed in the middle of the installation
[measured] Each time with a new drive, SIGKILL was sent to all processes some seconds after the start of AppPreInstaller, then the
system was booted once more and allowed to finish the installation, 8 times in total:

| Killed after (seconds) | Applications at that moment | After the second boot |
|---|---|---|
| 3, 8, 14, 20 | 59, 64, 67, 68 | 91 |
| 27, 35, 45, 58 | 71, 80, 87, 88 | 91 |

- In all 8 cases the names and states of the 133 packages and 91 applications were the same as after one complete installation,
  with 38 default tiles; there were no crashes, and the databases had no bad pages (only ESE's temporary file `tmp.edb` had some,
  and it is rebuilt every time).
- Earlier kernels had two errors that lost applications here, both corrected: copy-on-write of ESE database pages (which once lost
  Wallet), and ALPC messages without a number (a crash of DcomLaunch).
- 8 times do not prove that nothing can ever be lost. Windows has no completion mark per application; the only check is the
  complete list (`report.py`).

**There is one situation in which applications are lost** [measured, the kernel of 2026-12-27, core]: Windows writes an
application's tile first and finishes its registration in the StateRepository only afterwards. The tile of Settings is written
0.10 to 0.23 seconds after its turn has come; killed within 150 milliseconds after the write, the application is lost, at 300
milliseconds it is not.
- The next registration runs into the old tile and fails: `0x80070127` "Adding a tile failed", and the result for the package is
  `0x80073CF6`. One more attempt succeeds, even within the same boot.
- For system applications registered from `C:\Windows\SystemApps`, the installer makes only one attempt per run. The 9 that are
  registered after `POCKETNT.SETUP` all fail like this when killed while the tile is being written (LockApp comes before it). In
  that case the last application is missing, and yet the installer ends with the usual `0x80070002`.
- Applications that come from installation packages return by themselves: Windows first goes on installing the interrupted one and
  fails once, and then the installer installs it successfully. This was so for all 6: CommsPhone, ZuneMusic, Word, Photos, Camera,
  Store.
- None of the 10 system applications can be uninstalled (`IsUninstallable` is 0 for all of them; for 15 others it is 1), so if one
  is missing, it was certainly lost.
- The repair is done by the service W10MApps, see DESIGN.md 3.9 and 02-kernel.md section 5.

**Known behaviour: a second run loses the old-style link registrations of system applications.** [measured] The table
`XapExtension` has 87 rows after a complete installation; when the installation is continued after an interruption it has 84 or
85, and what is missing is `ms-cortana:`, `ms-contact-support:` and one file type of File Explorer. If the installer is run once
more after a complete installation (without oobe's mark), there are 71 rows, and the 13 `ms-settings…` of Settings are gone as
well.
- [proven] The cause is in `CPMProtocolDEHExt` of pacmanserver.dll (e3690, e3470): if the protocol's present handler is an
  application that belongs to the system, the registration is skipped. When a registration is repeated, the handler is the old
  record of this very application, and the old record is deleted afterwards. No influence of the kernel was seen; [inferred] it
  would be the same on a phone that loses power at the same moment. There is no phone to compare with.
- [measured] **No effect was found.** On a drive without these rows (a copy of the debugging drive): "All settings" in the action
  center, pressing and holding Wi-Fi, and "Storage" in the application list all opened the right page; "Get help" in Settings
  launched ContactSupport.exe (it is a 32-bit .NET program; since the kernel of the afternoon of 26 December it can draw its own
  page, see note 04 §5.1). [proven] The launcher (Windows.System.Launcher.dll) also queries the `Protocol` table of the
  StateRepository, and that table did not change. Not tried: opening a folder with that file type (`LaunchFolderAsync`), and
  `ms-cortana:`.
- Decision: keep what Windows does; the app does not reset the drive because of this, since that would throw away the answers the
  user has already given in oobe.

**How to tell that "everything is installed"**: AppPreInstaller has ended by itself (not by a signal), and
`Data\ProgramData\Microsoft\Windows\AppRepository\PACKAGES\2a4e62d8-…` (Settings, the last one in the list) exists. [measured]
None of the 8 interrupted drives had this directory, all 11 complete drives had it. The exit code cannot be used: both a normal
end and a failure can give `0x80070002`. It only shows that the processing of the list reached the end, not that every package is
there: it is the same when the last application itself is lost. Since 2026-12-27 the service W10MApps checks this and writes
`AppsComplete` only when all of them are there.

### 6.4 Sometimes every step stalls for 15 seconds (corrected)

[measured] In some boots the installation took more than 5 minutes, in others only about 70 seconds, with exactly the same
configuration. The cause has two layers, both seen in the code and confirmed by tests:

1. **Why it stalls** [proven] [measured]: for background processes with the policy `EmCreateProcess`,
   `RmpEnforcementApplyLimitsProcessHost` (e880) of psmserviceexthost.dll calls `NtSetInformationProcess` with 0x12 (priority),
   0x27 (page priority) and 0x21 (I/O priority) in turn, and gives up at the first error. Our kernel did not have 0x27, so the
   process ended with `0x8000FFFF` before its first instruction, and execmanserver's request after it waited up to 15 seconds
   (4535c).
2. **Why only sometimes** [proven] [measured]: the flag "policy table loaded" in rmclient.dll (object offset 0x18, the object is
   created at e130) is never initialised and keeps whatever was in the heap. When it happens not to be 0, the policy table is
   empty and the calls of item 1 do not take place. This is the behaviour of Microsoft's code and was not changed; on the phone it
   is [inferred] usually 0, that is, the policy is loaded.

The kernel now has both classes (0x21, 0x27). Verification (in both cases a private test option forced "policy loaded"; this
option is not in the product):

| | Times of five complete installations (seconds) | Stalls of 13 seconds or more | Applications |
|---|---|---|---|
| With the two classes | 71, 74, 70, 75, 99 | 0; the fifth has one place of 14 seconds, made up of several pauses of 4-7 seconds, which is not this kind of wait; its cause was not investigated | 91 each time |
| Without the two classes | 357, 355, 339, 332, 337 | 18 or 19 each time, always with 7 processes that ended with `0x8000FFFF` | 91 each time |

How to tell the two kinds of boot apart in the log: whether the policy type is `0xF` (loaded) or `0xFFFFFFFF` (empty) when
`execmanserver` requests a resource set.

### 6.5 Memory and device tiers
[measured] There is **no effect on the installation**: with a private test option that reports physical memory use as 80% and 96%,
the installation took 77 and 76 seconds, with 91 applications both times. In another run with 96%, a breakpoint was set in the
resource manager (psmserviceexthost.dll 35dc8): it really gets the highest level, 4, every second, and the installation was still
complete. Not tested: Start and foreground applications under such memory use.

- [proven] The resource manager's thresholds (defaults, not overridden in the registry): physical memory 75 / 90 / 95% (high /
  very high / critical), commit 50 / 70 / 90%. The values come from `GlobalMemoryStatusEx` and `NtManagePartition`.
- [proven] There are two tables of device tiers by total memory. The old table (`System\ResourceManager\TierThresholds`, limits
  644 / 1413 / 2245 MB) has 4 tiers, the new table (`System\ResourcePolicyStore`, limits 644 / 1413 / 2245 / 3076 / 6460 / 13162
  MB) is finer.

| Device | Old table | New table |
|---|---|---|
| Our virtual machine, 5988 MB | Tier 4 | Tier 5 |
| 950 XL, 3 GB | Tier 4 | Tier 4 |

In the new table 10 values differ between these two tiers; for example, `CommitTarget` for foreground applications is 2048 MB
instead of 1536 MB, and `InitialCommitEstimate` is 1024 instead of 768 MB.

### 6.6 Network
[measured] The installation **does not use the network**: 274 logs of runs (most of them complete or interrupted installations)
contain not a single DNS query and not a single connection. With no network interface at all and every connection refused, one
complete installation took 59 seconds, with 133 packages and 91 applications, the same as with a network.

### 6.7 Whether the user's changes are still there after a kill (2026-12-27)
Android can end all processes with SIGKILL at any time, so only what has already been written to files remains. The following was
done with the debugging drive (already past oobe).

**Only one kind of change is lost: the row that is deleted from the application list when an application is uninstalled.**

| Database | Change | After the kill |
|---|---|---|
| Tiles and application list (`TileDataLayer\Database\vedatamodel.edb`, tiledatamodelsvc) | Unpinning from Start, resizing a tile | Still there [measured] |
| Same | Uninstalling an application | **Lost**, also after waiting 60 seconds or 2 minutes [measured] (Excel, Clock+, Movies & TV) |
| Application packages (pacman.edb) | All | Every commit is written to disk at once [proven]; tested with one uninstallation [measured] |
| StateRepository, notifications (SQLite) | Uninstalling an application | Written to the file within 2 seconds [measured] |
| Contacts, calendar (Unistore, `store.vol`) | | Lazy commit, at most 120 seconds [proven], seen once in the times of the log files [measured]: **changes of the last 2 minutes may be lost**. Not tried with real contacts, People does not open on that drive |
| WebCache | | In the code a lazy commit without a time limit [proven], not tested |
| SettingSync | | Not tested; no account is signed in, and nothing has been written since the first boot |

**Cause** [proven] [measured]: the commits of tileobjserver.dll are all written to disk at once, with the single exception of
`CDBManager::DeleteTile`: it calls `EdbTable::Delete` outside a transaction, and that uses `JET_bitCommitLazyFlush` without giving
a time limit. The record stays only in the memory of the process until the next time a tile is changed (after the size of a tile
was changed, the deletion stayed [measured]), or until the database is closed. The database is closed 30 seconds after Start has
ended [measured], or when the service stops.
- There is no setting that could be changed: esent reads parameters from the registry only for programs that name a key of their
  own, and this service names none; a commit that explicitly asks to be lazy is not affected by any parameter [proven].
- Nor is some event missing: the service registers for no power events and no WNF states and accepts only "stop" and
  "pre-shutdown" [proven], so reporting "the screen is off" is of no use. esent asks only one thing, whether external power is
  connected (`GetSystemPowerStatus`): it writes when idle only with power connected, 60 seconds of quiet and more than 1% of the
  pages in the cache modified [proven]. After 6 minutes with power connected, this row had still not been written [measured].

**Consequence** [measured]: after a restart the application is back in the list with an empty icon, while the package is gone. The
user cannot remove this entry: uninstalling it again has no effect, and tapping it gives a black screen for a few seconds and then
returns to the list.

**Remedy** [measured]: use Microsoft's own "stop". About 1 second after `sc stop tiledatamodelsvc` the database is completely
closed, and the uninstallation of Word was still in effect after a kill; the service starts by itself the next time a program
needs it.
- StartHost.exe exits normally along with it and is started again by Windows. When Start is in the foreground it comes back after
  about 1 second, but the application list jumps back to the first page of Start; when another application is in the foreground
  (tried with Settings), nothing can be seen of it.
- No resident process is needed: the service publishes WNF_SHEL_TILEUNINSTALL (`0D83063EA3BD9075`) at every uninstallation. A
  trial service with a type 7 trigger (`Data0` = `7590BDA33E06830D`) was started on the spot, stopped the tile service 3 seconds
  later, and the database was written right after that.
- Decision: our own service W10MApps (`apps/setup`) does it, and it waits until some seconds have passed since the last
  uninstallation before it stops the service; it does not stop it while `setup.exe update` or AppPreInstaller.exe is running. It
  is published with the image and is there even without any applications of our own; it turns on developer mode only when our
  applications are on the drive. Empty entries that are already on a drive do not disappear through this.
- This is done; it is now `setup.exe` 1.3.2 (since 1.3.0 it also checks whether the system applications are complete, since 1.3.2
  it turns on developer mode, see 11-apps.md), the rule is in `full.toml`, and it is in the official image since 0.7. Tested on a
  drive with only this service and without developer mode [measured]. 1.2.1: all processes were killed about 23 seconds after
  Weather and View 3D had been uninstalled, and after the restart neither was there. 1.2.0: OneDrive and OneNote were uninstalled
  11 seconds apart, the database was written completely 12 seconds after the second one, all processes were killed one minute
  later, and after the restart neither was there; an uninstallation with `RemovePackageAsync` raises the same event. Windows
  restarts the tile service quickly, so "stopped" may never be seen; what has to be waited for is that it is no longer "stopping".

**Killed halfway through writing** [measured]: 20 times all processes were killed within 0 to 2.2 seconds after the tile service
was stopped (while `EDB.log`, `EDB.chk`, `vedatamodel.edb` and `.jfm` were being written), and the system was booted again. All 20
times it was the same file, and the tiles of Start were all the same. This could not be tested for Unistore: UserDataSvc stayed at
"stopping", and Unistore did not write.

## 7. Number of processes

Second boot, after a complete installation, PhoneSvc running, no user action, 9 minutes, **one measurement**. With `vm.sh` our own
kernel has 4 processes, in the app 1, so 3 are subtracted. "Shell" means oobe.exe and its RuntimeBroker.

| Time | Measured | In the app | Without the shell |
|---|---|---|---|
| 6.4 seconds (peak) | 29 | 26 | 24 |
| 7.5 - about 125 seconds | 28 | 25 | 23 |
| After 126 seconds | 26 | 23 | 21 |
| After 303 seconds | 25 | 22 | 20 |

Ended by Windows itself: NgcSvc (124 seconds), AntiTheftSvc (126 seconds), AppXSvc (303 seconds).

| Processes once stable | Services | Started by |
|---|---|---|
| host, wininit, services, lsass, sihost, dwm | | |
| DcomLaunch | BrokerInfrastructure DcomLaunch Power SystemEventsBroker | Automatic |
| RPCSS | RpcEptMapper RpcSs | Automatic |
| netsvcs | BITS ProfSvc UserManager; TokenBroker | Automatic; COM |
| WPTCBCritical | AccountProvSvc execmanservice pacmanservice TaskSchedulerSvc; StateRepository | Automatic; COM |
| WPTCBNoNetwork | LaunchAppSvc StorageSvc; tiledatamodelsvc | Automatic; COM |
| LocalService | FontCache nsi | Automatic |
| LocalServiceNoNetwork | BFE CoreMessagingRegistrar MpsSvc | Automatic |
| WPNetwork | InputService | Automatic |
| NetworkService | CryptSvc Dnscache | Automatic |
| LocalServiceNetworkRestricted | Dhcp; TimeBrokerSvc | Dependency; RPC trigger |
| UnistackSvcGroup | UserDataSvc PimIndexMaintenanceSvc UnistoreSvc; WpnUserService CDPUserSvc | InputService; COM |
| WPCritical | PhoneSvc | Automatic |
| AppAccountGroup | WininetCacheSvc | On demand |
| DllHost `{7966B4D8-…}` | WebPlatStorageBroker, see 7.3 | COM |

**Merging svchost groups**: at first no group was merged; since 2026-12-27 three groups are merged; the rules, the numbers and the
reasons why others cannot be merged are in 7.4. The table above is from before the merge.

**With Settings and File Explorer both open** [measured] (a copy of the debugging drive, one session): 31 during use, 29 after 3
minutes without any action. Of these, `cmd.exe` and `ping.exe` belong only to the test, and the kernel has 2 processes fewer of
its own in the app, so about 25 in the app; this drive did not yet have the auto-start powernotif (one more group, WPNoNetwork),
so the present image has about 26 [inferred].

**Peak of the first boot** [measured] (while the installation is running, counted every 0.2 seconds, one run): 32, for about 9
seconds in total; 30-31 during the rest of the installation. Of these, `settle.exe` and `chamber.exe` belong to the test, and the
kernel has 2 processes fewer of its own in the app, so about 28 in the app [inferred].

### 7.1 PhoneSvc
The licence page of oobe waits for `1188063da3bc3875`, which PhoneSvc publishes, so the service was set back to automatic start.
On every first boot it made the session end: `GetUserGeoID` returned -1, and PhoneUtil.dll 3c0e4 accessed a null pointer. No
package sets the region, and oobe writes `Nation=244` only a few seconds later. The configuration now writes the same value in
advance. [measured] `SetUserGeoID(45)` replaces it, and it is still 45 after a restart; oobe's region page itself was not tested.

### 7.2 WNF triggers (type 7)
37 services have such a trigger. 16 of them wait for the same state, `418a063ea3bc3875`; [inferred] from the programs that use it,
it means "first-time setup completed". They are bssvc, btconnmgr, cdpusersvc, commsmessageservice, dssvc, entappsvc, lfsvc,
msgsmstransportsvc, onesyncsvc, pimindexmaintenancesvc, powernotif, proximitysvc, semgrsvc, srumsvc, wininetcachesvc and
wpnuserservice. So far no step has needed these triggers, so none of them was added. Type 7 itself works on our kernel [measured]
(the trial service of 6.7); our own service W10MApps is started by it.

### 7.3 DllHost `{7966B4D8-4FDC-4126-A10B-39A3209AD251}`
[measured] It is started by COM about 10 seconds after the boot, does not load its `webplatstorageserver.dll`, and then stays for
good. The reason is that COM refuses the first activation request:
- [proven] The `AccessPermission` of this AppID allows only INTERACTIVE (S-1-5-4), SYSTEM, application containers and one
  capability SID.
- [measured] The token that comes with the request is none of these (the result of the access check is 0).
- [inferred] The request comes from WininetCacheSvc: at the same moment it creates the port `webplatstorage_…`, and it logs on as
  a **service** with `.\DefApps`; the token that lsass gives to a service logon does not contain INTERACTIVE. It should be refused
  in the same way on the phone; this was not looked at on a phone.

So no gap on our side was found, and nothing was changed. The cost is one idle process.

### 7.4 Merging svchost groups (2026-12-27)

When the child processes of all applications together exceed 32, Android ends the host of the session, and all of Windows ends
with it. So the fewer processes there are when idle, the more applications can be opened. The rules are the `[[group]]` entries of
the configuration (`01-image.md` section 7); no Microsoft file was changed.

| From | Services | To | Saves | Privileges gained (a process gets the union of all) |
|---|---|---|---|---|
| LocalServiceNetworkRestricted | Dhcp, TimeBrokerSvc, NgcCtnrSvc, Audiosrv | LocalService | Always 1 fewer | `SeIncreaseWorkingSetPrivilege` |
| LocalSystemNetworkRestricted | NgcSvc, AudioEndpointBuilder | WPTCBNoNetwork | 1 fewer during the first 2 minutes; always 1 fewer when there is sound | `SeSystemProfilePrivilege` |
| WPTCBNetwork | AntiTheftSvc | netsvcs | 1 fewer during oobe and the installation of applications | Audit, LockMemory, ManageVolume, Security, Shutdown |
| LocalSystemNetworkRestricted | NcbService | netsvcs | Always 1 fewer, only for later kernels: since `NtAlpcCancelMessage` was corrected it no longer ends by itself (see 10-wifi.md section 6) | None. [proven] Compared by the build tool; this row has not been run on its own yet |

[measured] Counts in the app (the measured number minus `cmd`, `ping` and the 2 additional processes of the kernel itself;
debugging drive, at Start, no user action):

| | Before | Now |
|---|---|---|
| 20 seconds after the boot, 5 alternating boots each | 24 (svchost 16) | 22 (svchost 14) |
| After 5 minutes (both wsappx have ended by themselves), once each | 22 | 21 (svchost 13) |
| Peak of the first boot, including the test programs: once before, 3 times now | 31 | 28, 28, 29 |
| Moment at which StartHost starts, average of 5 | 7.7 seconds | 7.3 seconds (within the error) |

What the merge gives up:

- When one service crashes, all those in the same process end with it. [measured] Before the merge, the hosts of netsvcs and of
  WPTCBNoNetwork were killed separately; the session went on both times, the services came back after 12 and 3 seconds, and the
  tiles of Start were still there. nsi, Dhcp and TimeBrokerSvc in LocalService are restarted by the service manager only after 120
  seconds [proven].
- The token of the process contains the SIDs of all its services, so Dhcp and the others can open files that are meant only for
  NgcCtnrSvc. The owner of that folder has always been LocalService, which could change the access rights all along, so not much
  is lost [proven].
- svchost.exe decides by the settings of the group who can connect to the COM objects of the process. LocalService and
  WPTCBNoNetwork allow application containers, the two original groups do not [proven]. So if the services that were moved have
  COM objects, applications can now connect to them; the checks of the interfaces themselves are unchanged.
- The `RpcExceptionFilterMode` of WPTCBNoNetwork is 0: an error inside an RPC call ends the process and is no longer swallowed
  [proven].
- NgcCtnrSvc is the only one without a list of privileges (which means all privileges of the account); the configuration gives it
  three: ChangeNotify, CreateGlobal, Impersonate. Its two DLLs import no function that enables privileges, starts a process with
  another token or writes audit records [proven]. So the whole LocalService process has fewer privileges than the original
  LocalServiceNetworkRestricted.
- In the second and third rows both sides are SYSTEM with Tcb and Debug, so the additional privileges have no practical meaning
  [inferred]. NgcSvc keeps keys, so it was put into a group without network services.

**What cannot be merged, and why**:

- **Two services that use `esent.dll` must not be in the same process**, unless each of them has been examined. Some of its
  settings (page size, configuration, maximum number of instances and others) apply to the whole process and can be set only
  before the first instance. There is no crash and no error message either:
  - [measured] tiledatamodelsvc (WPTCBNoNetwork) and BITS (netsvcs) together: the tile database does not open, the system runs
    `tdlrecover.exe -reregister -resetlayout -resetcache`, and **the layout of Start is lost**.
  - [measured] WininetCacheSvc (AppAccountGroup) and UnistoreSvc (UnistackSvcGroup) together: the web cache works, but it is
    created with pages of 4 KB instead of the 32 KB that wininet wants. An existing 32 KB cache is expected not to open
    [inferred].
  - pacmanserver sets these parameters too [proven], so WPTCBCritical takes no other service with a database.
- Giving BITS a group of its own is of no use [measured]: it starts within a few seconds after the logon and did not end by itself
  in 8 minutes, so what was saved is added back. What starts it is probably the push platform wpncore [inferred].
- There is no group that contains only services that are not needed, so stopping services does not save a process: for example,
  BFE and MpsSvc (needed to register applications) are in one group with CoreMessagingRegistrar; powernotif feeds the battery
  icon; PhoneSvc publishes the state that oobe waits for.
- When a service in WPTCBCritical crashes, the failure action is to restart the system [proven]. A crash of any service merged
  into it would become a restart of the session.
- InputService, PhoneSvc and powernotif each use an account of their own (WPNETWORK, WPCRITICAL, WPNONETWORK), and none of the
  three accounts contains the group memberships of another. Changing the account means giving a service other rights.
- The `ServiceSidType` of LocalServiceNoNetwork is 3 (a restricted token). NetworkService is another account. DcomLaunch, RPCSS
  and wsappx are left alone.

So with configuration alone, 17 processes when idle cannot be reached; 21 is the safe lower limit.

**From the next image on, Wcmsvc starts automatically** (Microsoft's original Start = 2; it used to be disabled because there is
no Wi-Fi device). Without it, the 64-bit WinHTTP and all WebViews cannot open web pages; starting it on demand does not work
either, because nobody starts it ([measured] 0 of 4 pages, with automatic start 4 of 4). RpcSs, AccountProvSvc and NSI, on which
it depends, are all there. Old kernels do not have the WMI events it wants, and it ends with 4200. It is in the group WPNoNetwork,
whose process is running all the time, so there is no additional process.

**With Wi-Fi turned on** [proven]: WlanSvc is in LocalSystemNetworkRestricted, which means one more process; it does not use
`esent.dll` and its account is the same as that of netsvcs, so it can be merged into it. [measured] It was run like this: 21
processes resident, 27 at most. The kernel part has been merged, the rule is in `profiles/wifi.toml`, and the service `pntwifi` is
in netsvcs as well; the present profile does not include it, for the reason see `01-image.md`.

### 7.5 Time limits and memory: four switches of Microsoft's own (2026-12-27, from the next image on)

| Value | In the image | Without it | Why |
|---|---|---|---|
| `HKLM\SYSTEM\WatchdogTimers`, `EmAckTimout` (spelled like this), DWORD, milliseconds | 30000 | 10000; this key did not exist originally | The first launch of a 32-bit application has to translate code and may take more than 10 seconds. `ExecManServer.dll` reads it once when it starts; it is not under `CurrentControlSet` |
| `HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\Explorer\ActivateTimeout`, the unnamed value, DWORD, milliseconds | 40000 | Microsoft's value is 20000 | Same, for UWP applications. `ActivationManager.dll` and `modernexecserver.dll` read it; the two other values in the same key are left alone |
| `HKLM\SYSTEM\ControlSet001\Services\CoreUI\Navigation\Timeouts`, `FirstPartyAnimation`, DWORD, milliseconds | 30000 | Microsoft's value is 5000 | The time the shell waits for an application to show itself; this is the limit that a slow first launch of a 32-bit application runs into. The name is in `CoreUIComponents.dll`. The other values in the same key are left alone |
| `HKLM\SYSTEM\ResourceManager`, `RebootOnLowCommit`, DWORD | 0 | Counts as "yes" | When committed memory has reached the limit and there is no application left to end, `PsmServiceExtHost.dll` makes the critical DcomLaunch fail, and the whole session restarts. The kernel reports this situation only on drives that have this value (versions after 0.7) |

The names, types and units were read out of Microsoft's DLLs [proven]. The first two were tried in the virtual machine and both
take effect [measured]: with `EmAckTimout` 30000, the application was ended only 30.0 seconds after its launch (originally 10.0
seconds); with `ActivateTimeout` 40000 it was 41.0 seconds (originally 21.0 seconds). `FirstPartyAnimation` was also tried with 30000.

Whether the user can get away now that the wait is longer [measured]: while the application is not shown yet, the Windows key and
the task switcher work at once. The Back key has to wait for a time of Windows' own: about 5 seconds for system applications, and
then Windows ends the application; for installed applications there was still no reaction after 6.5 seconds, and longer was not
tried. An installed 32-bit application was stopped at six moments of its launch, and `ThirdPartyTargetState` (12000) had no effect
at any of them, so it is not changed.

## 8. Known difference: the firewall

MpsSvc and BFE run as they are, and the rules are written into the WFP part of the kernel (`nt/wfp.cpp`). It stores these rules
and reads them back truthfully, and it refuses requests that it cannot fulfil, but **the rules do not act on sockets**; when it
meets the first blocking rule, it logs this once. Inbound protection is the job of our socket layer and is stricter than the
phone's rules; outbound stays open.

## 9. A provisioned image

Purpose: the phone does not have to repeat the installation on its first boot.
`provision/provision.sh device-directory [build [output]]` starts from `work/rootfs/core`: it boots a new drive on the device,
lets Windows install by itself, and then fetches the changes; `w10m-image build --provisioned output` merges them into the image.
Without this argument the result is an image that is not provisioned; both kinds can be built. The result records the SHA-256 of
the original drive and is refused for any other drive. The registry journal is merged into the hives by the tool, by the kernel's
rules; no value is written by hand.

**What is not taken into the image** (`crates/w10m-image/src/own.rs`; `verify` checks every image for the same things):

| | What is done |
|---|---|
| SAM, SECURITY (DPAPI keys, `NL$KM`, passwords of service accounts) | Set back to those of the original drive |
| `MachineGuid`, `AuditPolicySD` (encrypted with this machine's key), `RNGAuxiliarySeed`, `LsaPid` | Set back to those of the original drive |
| oobe's own keys (it writes `NextSection`=0, `BMRState` and others even without the user) | Set back to those of the original drive |
| Master keys (`Microsoft\Protect`), keys and password vaults, the whole directory of the licence service | Not fetched, those of the original drive are kept |
| The user's answers: `EulaAccepted`, `Done`, `AcceptedPrivacyPolicy`, `PrivacySettingsPageAccepted`, `OobeCompleteTime`, telemetry, speech, advertising | If one appears, **stop with an error** |
| Other data encrypted with this machine's key (recognised by the DPAPI header) | If any appears, **stop with an error** |

- Basis of this list [measured]: a comparison of two independent first boots; of 2930 common values 220 differ, almost all of them
  the ones above and times.
- `provision.sh` stops when Store applications have no licence, so at present no official provisioned image is produced.
- The boot key, the machine SID and the accounts are generated once when the image is built (01 section 6) and are **the same for
  all installations of one image**; the secrets generated on the first boot are different for every installation.
- The security descriptors of the files are recorded in `descriptors.tsv`, which the pack program does not handle yet.

**Present state: it cannot produce a result yet.** [measured] It was run with a real first boot: copying the drive, booting,
installing the 91 applications and fetching the changes all worked, but `w10m-image provisioned` stopped at the
`Settings\settings.dat` of an application: this is a hive of version 1.3 (the template is `System32\settings.dat`), and the tool
reads and writes only newer versions. Checking the list, merging into the image and `verify` have therefore never been executed;
there are only unit tests.

**Decision: not used for the product for now**, kept as an option for slow phones. The first installation takes only 70-120
seconds, just while the user is doing the first-time setup. What has to be done before it is enabled again:
0. Make `regf.rs` able to read and write hives of version 1.3 (see the present state above).
1. `provision.sh` stops when it meets Store applications without a licence (see above); first it has to be decided how to treat
   them.
2. The tool has to write `AppInstallerCompleted`=1 after the installer has ended by itself and the list is complete, and has to
   state this in its report; otherwise oobe installs once more (6.1). At present `own.rs` refuses this value.
3. `w10m-pack` has to be able to store `descriptors.tsv` and to write it as `user.nt.security` when unpacking.
4. The drive must have `POCKETNT.SETUP` and `POCKETNT.APPS`, but no `POCKETNT.JOURNAL`; the app's check of the state has to accept
   such a drive.
5. Boot from the merged drive and check the number of processes and the applications. This has not been done yet.

## 10. Not finished
- Store applications cannot be launched (section 4); this will not change.
- No installation has been done with `full`.
- The two links of 6.3 that were not tried; Start under high memory use.
