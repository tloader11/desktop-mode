# NOTES — Desktop Modus

The development log for Desktop Modus: findings, measurements and dead ends, in the order they happened. Sections are dated; a later entry can supersede an earlier one, and the earlier entry then points to it. For what the project does now, see `README.md`.

`phone-state/` (referenced below: `CHANGES.md` with every change made on the phone and its undo command, settings backups, decompiled system files) is kept on the PC only. It is not in git, because device snapshots may contain private settings.

## Goal

Make an external monitor usable from a **Xiaomi 18 Pro Max on HyperOS 4 (Android 17)**. Out of the box, the external display only **mirrors** the phone. HyperOS's real desktop / second-display mode is locked behind root.

## Starting point: DisplayAutoRes (superseded)

The first plan, carried over from an earlier claude.ai chat, was **DisplayAutoRes** (`nl.code4.displayautores`, not in this repository): when a monitor is connected, reshape display 0 with `wm size` via **Shizuku** (e.g. `wm size 1440x2560`, undo with `wm size reset`) so the mirrored image fills the monitor. It was replaced by a real second display through HyperDesktop Unlock (below) and then by the Desktop Modus app. Its open questions (does `wm size` follow rotation on HyperOS 4, does it last when Shizuku is started through root) were never answered.

## Device situation: temporary root

- The phone has **temporary root** (a kernel exploit loaded after boot and handed to a KernelSU-based manager such as KernelSU-Next or SukiSU).
- **Only soft reboots are allowed** (from the KSU manager's power menu). A normal or full reboot loads the stock kernel and loses root and every module mount.
- **The system updater must stay frozen.** An OTA could patch the exploit and permanently blow the qfuse.
  **Done on 2026-11-27: `com.android.updater` is suspended and was force-stopped.**

  `pm disable-user` does **not** work on this device. As shell it fails with "Cannot disable system packages", and even as root (KernelSU) HyperOS refuses with "Cannot disable miui core packages". `pm suspend` works instead:
  ```sh
  su -c 'pm suspend --user 0 com.android.updater'     # freeze
  su -c 'am force-stop com.android.updater'
  su -c 'dumpsys package com.android.updater' | grep -o 'suspended=[a-z]*'   # check: suspended=true
  su -c 'pm unsuspend --user 0 com.android.updater'   # undo, only when deliberately updating
  ```
  Suspension is stored in the package restrictions under `/data`, so it should survive reboots. Re-check `suspended=true` after any reboot anyway. Also turn off automatic update downloads in Settings, and never tap "check for updates".

  Updater-related packages found on this device:
  - `com.android.updater`: HyperOS OTA updater. **Suspended.**
  - `com.miui.cotaservice`: carrier customization updates (COTA). Left alone for now; could be suspended the same way.
  - `com.orange.update`: Orange carrier updater. Already disabled.
  - `com.google.android.configupdater`: Google certificate and config updates, not system OTA. Leave alone.

## Device facts

- Model `2611FPNFAG`, codename `madrid` (`madrid_eea`), Android 17, HyperOS OS4.0
- Native display: 1208x2624, density 480
- Wireless ADB: this PC is already paired; `adb connect <phone-ip>:<port>` is enough. The port changes whenever wireless debugging restarts, which can happen on a soft reboot (it went from 40951 to 35247 on the 4th one, and the phone first asked to re-approve debugging). Find the new port with `adb mdns services`.
- Window mode: `enable_freeform_support=0` and `force_resizable_activities=0` (developer options "Enable freeform windows" / "Force activities to be resizable" switched off to avoid floating windows; needs a soft reboot). `force_desktop_mode_on_external_displays` stays `1`.
- Temp root shows up as `uid=0 context=u:r:ksu:s0` (KernelSU) through `/system/bin/su`

## Alternative: real desktop via HyperDesktop Unlock

Plan for running the HyperDesktop Unlock LSPosed module under temp root:

1. Freeze the updater (above).
2. Start temp root, then confirm the KSU manager shows root.
3. Flash **Zygisk Next**, then **Vector** (the maintained LSPosed successor that works on HyperOS 4 / Android 17), via KSU manager → Modules → Install from storage.
4. **Soft reboot #1**, so zygote restarts with Zygisk present.
5. In the Vector manager, re-enable modules if the KSU manager disabled them as a bootloop guard. Install and enable HyperDesktop Unlock with scope: **System Framework, System UI, Settings**.
6. **Soft reboot #2**, then plug in the monitor. You should get a real second display.

**Status 2026-11-27: installed and running.**
- Modules: Zygisk Next 1.5.3 (`zygisksu`) and Vector v2.2 canary 3119 (`zygisk_vector`), installed with `ksud module install`
- Soft reboot command: `su -c '/data/adb/ksud soft-reboot'` (from adb, run it detached with `setsid nohup ... &`); wireless ADB survives it
- Check Zygisk: `/data/adb/modules/zygisksu/bin/zygiskd status`, looking for `zygote_states:1` and `inject_state:1`
- Vector CLI: `/data/adb/modules/zygisk_vector/cli status | modules ls | scope ls <pkg>`
- HyperDesktop (`io.github.the_marox.hyperdesktop`, v1.12.14) is enabled with scope `system`, `android`, `com.android.systemui`, `com.android.settings`
  - **Gotcha:** via the CLI, "System Framework" must be given as `system/0`. The module's declared `android` scope alone does NOT load it into system_server, so Xiaomi's mirroring enforcer (`forceEnableMirrorBuiltInDisplaySettingIfNeeded`, written by `pkg:android`) kept resetting `secure mirror_built_in_display` back to 1, and the monitor stayed `canHostTasks false`.
  - With `system/0` added (plus a soft reboot), the system_server self-check reports everything OK and logs "neutralizzato forceEnableMirrorBuiltInDisplaySettingIfNeeded()".
- Desktop launcher: **Smart Dock** (no longer used since 2026-11-30, see "Smart Dock dropped"; `cu.axel.smartdock` 1.15.0, from F-Droid; installed with root `pm install` because HyperOS blocks the ADB install). It has overlay and usage access and its `DockService` accessibility service enabled.
  - **Gotcha:** Smart Dock draws its dock on the phone (display 0) unless "Prefer secondary displays" is on. Its internal key is `prefer_last_display` in `/data/data/cu.axel.smartdock/shared_prefs/cu.axel.smartdock_preferences.xml`, and it is off by default. It is now set to `true`; after changing it, force-stop Smart Dock and toggle its accessibility service.
  - Manual launch on the monitor: `am start --display 2 -c android.intent.category.SECONDARY_HOME -n cu.axel.smartdock/.activities.SecondaryLauncherActivity`
  - External monitor: display 2, Samsung 2560x1440; screenshot with `screencap -d 7073598884802689656 -p out.png`
- Module log: `/data/adb/lspd/log/modules_*.log`. Its self-check after soft reboot #2 reported for SystemUI "desktop-flags OK, dialog OK, auto-launch OK" on the first pass, but a second pass reported "dialog MISSING, auto-launch MISSING"; Settings reported "topology-fix MISSING". There were no HyperDesktop log lines from system_server.
- Bug #996 (crashing `vectord`) did not appear with canary 3119; the service stayed up
- Global settings `force_desktop_mode_on_external_displays`, `enable_freeform_support` and `force_resizable_activities` are all `1`
- **After every temp-root session** (i.e. after any full reboot), the modules must load again: temp root → soft reboot.

**Prepare Desktop Modus app** (`prepare-desktop-modus/`, package `nl.tflabs.prepare_desktop_modus`): run it after every re-root. "Check" reports; "Prepare" fixes, then soft-reboots after a 10 s countdown you can cancel, and re-checks afterwards. It must be allowed in KernelSU → Superuser. Root commands go through `su --mount-master`, because without it Android's app data isolation hides other apps' `/data/data` dirs, e.g. Smart Dock's prefs. The Check path passed all checks on 2026-11-27; the Prepare / soft-reboot / re-check path has not been tested on the device yet. Install with root `pm install` (HyperOS blocks `adb install`).

**Linux Terminal VM crash = Gunyah page fault that crosvm cannot handle (platform bug).** The main crosvm logs `unknown gh exit reason: 3`, then `vcpu crashed`, then exit status 33.
- Exit reason 3 is `GUNYAH_VCPU_EXIT_PAGE_FAULT`. The host kernel's `gunyah_demand_page()` failed to provide memory for a guest page (drivers/virt/gunyah/gunyah_vcpu.c, android16-6.12). crosvm's Gunyah backend has no handler for it, so it returns EINVAL and the vCPU crashes.
- Observed: at 4 GB the VM dies about 2:45 after boot even when idle. At 2 GB it dies after 2–7 minutes of heavy work (the KDE install). It still dies with zram swap off, so swap is NOT the cause (swap was turned back on). The sound errors were real but only a side issue.
- So the VM is not usable for heavy work on this phone/firmware. (Superseded: the cause was found below, and with `gup_retry` plus huge pages a 4 GB VM is stable.)
- Traced with a kretprobe on `gunyah_demand_page` (`vm/trace-gunyah.sh start|dump|stop`). About 44k failures with `-ENOENT` are harmless noise (MMIO accesses: serial port 0x3f8, 0x2c0xxxxx, plus Xiaomi's own crosvm_oemvm/trustedvm). The fatal one is a single `ret=-12` (`-ENOMEM`) on a guest RAM write (e.g. gpa 0xb6832000, 0xcaa7a000) via the page-fault path `gunyah_vcpu_ioctl+0x350`.
- Ruled out: RLIMIT_MEMLOCK (crosvm's is unlimited; VmLck about 590 MB is fine), zram swap, and host free RAM (4.6 GB was free).
- Huge pages tried (`"hugepages": true` in vm_config.json plus `shmem_enabled=advise` plus compact_memory): only about 6 MB got THP because host memory is too fragmented. It still crashed after 3 minutes, so this was reverted.
- Most likely cause: Gunyah's own memory runs out (`GUNYAH_ERROR_NOMEM`) from 4K demand-paged mappings.
- **ROOT CAUSE (proven with probes, `vm/trace-gunyah2.sh`):** the -ENOMEM comes from **`pin_user_pages_fast()`** (called at `gunyah_demand_page+0xcc`), i.e. Android's kernel failing to long-term-pin crosvm's page. It is NOT the hypervisor: the hypercalls, Qualcomm's TrustZone path (hyp_assign/scm), mtree, and account_locked_vm all succeed. A long-term pin has to migrate pages out of CMA (530 MB, almost fully used) into free ordinary memory. Android keeps only about 250 MB truly free (min_free_kbytes 22 MB, watermark_scale_factor 47), so the pin fails when no free page is available.
- **Workaround that gets 3 GB:** (1) host `echo 300 > /proc/sys/vm/watermark_scale_factor`; (2) before starting the VM, `sync; echo 3 > drop_caches; echo 1 > compact_memory`; (3) a guest service `pretouch-ram.service` (runs `/usr/local/sbin/pretouch-ram`, which fills a tmpfs with zeros up to MemAvailable-128 MB at boot), so the host pins ALL guest RAM within about 12 s of boot. Result on 2026-11-28: a 3072 MB VM was pinned to 3.1 GB and survived a 12-round soak (2.35 GB RAM fill + 2 GB disk write per round) with 0 probe events. One earlier 3 GB run with the same setup DID crash during the load test (no probes were active then), so this is not yet fully proven; the probes were left on to catch the next one.
- **Exact mechanism (4 GB boot crash, 2026-11-28 01:17):** `check_and_migrate_movable_pages_or_folios` returns -EAGAIN several times, then `migrate_pages` returns 1 (one page not migrated), then the check returns -ENOMEM, `pin_user_pages_fast` fails with -12, and gunyah_demand_page fails with -12. Two vCPUs (vcpu6, vcpu3) faulted on the SAME guest page (gpa 0x80714000) at the same moment. The page sat in a CMA area and had to be migrated before the long-term pin, but the migration failed because the page was busy. So it is a race on CMA-resident guest pages, not a lack of free RAM (4.7 GB was free). The bigger the VM, the more of its pages land in CMA.
  - The boot parameter `restrict_cma_redirect=false` lets ordinary movable memory (incl. crosvm's) go into CMA. It is a kernel variable (`D restrict_cma_redirect` in kallsyms) with NO runtime sysfs switch. The CMA areas' `gcma` flag is read-only. The CMA debugfs `alloc` could reserve CMA pages, but driver areas (Wi-Fi, DSP, display) make that risky.
  - Real fix options: a KernelSU-loaded kernel module that either sets `restrict_cma_redirect = true` (so VM memory never lands in CMA), or retries the failed migration (turns that -ENOMEM into -EAGAIN). Neither has been built yet.
  - Practical state: 3 GB plus boot pinning works (one crash in about 4 runs); 4 GB crashes at boot.
- **There are TWO different -ENOMEM causes** (seen 2026-11-28 with probes):
  1. The CMA migration race in `check_and_migrate_movable_pages_or_folios`. Fixed by the kernel module **`kmod/out/gup_retry.ko`** (kretprobe; it rewrites -ENOMEM to -EAGAIN for `crosvm_vcpu*` threads, capped at 1000 retries / 500 ms). Load it with `insmod`. It works immediately, survives soft reboots, and is gone after a full reboot. Stats are in `/sys/module/gup_retry/parameters/{rewrites,giveups}`. It is built reproducibly with `kmod/build.sh` (Docker, exact clang-r584948c, vermagic and CRCs verified against stock zram.ko).
  2. **Gunyah itself returns NOMEM**: `gunyah_hypercall_addrspace_map` returns 10 (GUNYAH_ERROR_NOMEM), so `gunyah_vm_provide_folio` returns -12. This is the hypervisor's own memory, and the module cannot fix it. Seen once at a 3 GB boot.
- **VM sound crash, round 2:** with only the first 7 SELinux rules, the sound backend got further and then `abort()`ed ("getNativeInterface failed"; denial: `system_server -> crosvm_vu_snd binder transfer`), which killed the VM. Fixed by adding binder rules (`vm/vm-sound.sepolicy.rule`, now 13 rules; also in the app).
- **gfxstream (GPU) attempt — blocked on Adreno:** the Terminal hides gfxstream via `R.bool.gfxstream_supported` (overlayable only by product/system/vendor RROs). A static RRO bind-mounted into /product/overlay worked (supported=true), but Google's gfxstream host in crosvm then aborts: `Failed to find memory type for ColorBuffers` (with the hard-coded features `VulkanAllocateHostVisibleAsUdmabuf`/`ExternalBlob`, set in the Terminal app's `overrideConfigIfNecessary`; vm_config.json renderer_features are ignored). The overlay is reverted (APK deleted from the bind dir + soft reboot). Note: KernelSU 3.3.1 does NOT mount module `system/` files (it needs a metamodule). The bind of `/data/adb/terminal_gfx/overlay` over /product/overlay is still in place but now holds only Xiaomi's original 111 files (labels system_file).
- **4 GB with gup_retry loaded (2026-11-28): still crashes at boot, from the hypervisor.** `gunyah_hypercall_addrspace_map` returned 10 (GUNYAH_ERROR_NOMEM) at gpa 0xefe80000 (about 1.8 GB in); there were no migration failures, so `rewrites=0`. Gunyah's own memory for 4K stage-2 mappings runs out. This is the remaining limit and the module cannot help. The only lever left is fewer and larger mappings (THP-backed guest memory, `"hugepages": true` plus shmem THP), which needs unfragmented host RAM. Back on 3072 MB.
- **4 GB WORKS with huge pages (2026-11-28, right after a fresh re-root + Prepare):** `"hugepages": true` in vm_config.json (backup `vm_config.json.nohp`), `shmem_enabled=advise`, `defrag=madvise`, then drop_caches plus 3x compact_memory (which gave about 300 free 2 MB and 80 free 4 MB blocks), then start at 4096 MB. Result: 702 THPs (about 1.4 GB) were used, `ShmemPmdMapped` was about 480 MB, and the rest was 4K. `VmLck` shows about 2.6 GB because each THP is counted as one 4K page, but in reality all 4 GB is pinned. A 12-round soak passed with the VM alive and `rewrites=0`. Even partial THP coverage keeps Gunyah under its mapping limit. Prepare Desktop Modus now enforces this (checks "Huge pages for VM RAM" and "Linux VM config: hugepages true", VM_MEMORY_MIB=4096), and Start Linux VM sets THP and compacts 3x.
- **KDE Plasma is the VM desktop by default** (2026-11-28): the user unit `~/.config/systemd/user/plasma-vm.service` runs `/usr/local/bin/plasma-vm-session`, which waits for droid's seat0 logind session, exports XDG_SESSION_ID/SEAT/VTNR, then runs `startplasma-wayland` (kwin on DRM, software GL via llvmpipe). weston.service and weston.socket are masked. To fall back: `systemctl --user disable --now plasma-vm; systemctl --user unmask weston.socket weston.service`.
- **Colours fix:** with OpenGL (llvmpipe), KWin scans out `AB24` (ABGR8888), but the Terminal's Display reads XRGB8888, so red and blue are swapped (blue looks yellow). Fixed by setting **`KWIN_COMPOSE=Q`** (QPainter backend, XRGB8888) in `plasma-vm-session` and `~/.config/environment.d/50-kwin-vm.conf`. The user confirmed the colours are correct (2026-11-28).
- **Plasma said "offline" although the network worked:** Google's VM image configures the NIC via netplan to systemd-networkd, and netplan's udev rule sets NM_UNMANAGED, so NetworkManager (which Plasma asks) saw nothing. Fix (observe-only, networkd still configures the NIC): `/etc/udev/rules.d/91-nm-observe-vm-nic.rules` (sets NM_UNMANAGED=0 for enp*), `/etc/NetworkManager/conf.d/90-vm-observe-only.conf` (`no-auto-default=*`), and `/etc/NetworkManager/conf.d/91-connectivity-check.conf` (Debian's network-test.debian.org check). Result: `enp0s12: connected (externally)`, NM state `full:connected`. A side effect of the "offline" state: Discover's home page said "Unable to load applications" (it never fetched the featured list; `~/.cache/plasma-discover` was missing). Restarting Discover after the NM fix solved it.
- **SSH relay is self-locating:** the VM's address changes across soft reboots (10.110.139.x, then 10.20.99.x). `/data/local/tmp/vmrelay.sh` (root, on the phone) restarts the relay; on every connection it looks the VM up via `ip neigh show dev avf_tap_fixed`, falling back to host .120 -> .118.
- **Prepare Desktop Modus** now bundles `gup_retry.ko` (assets). The check "Kernel module gup_retry loaded" makes Prepare copy it to `/data/adb/pdm/` and `insmod` it, but only if `uname -r` is exactly the kernel it was built for.
- **Older finding: VM memory of 1024 MB was stable without the workaround.** The crash happens once crosvm's mapped guest memory (`VmLck`) reaches about 1.3–1.4 GB (measured: 1.39 GB at the 2 GB crash). At 1 GB, `VmLck` plateaus at about 1.04 GB, and the full KDE install (929 packages) completed with `EXIT=0` on 2026-11-28 without a crash.
- To set it: force-stop the Terminal, then set `memory_mib` to 1024 in `/data/data/com.android.virtualization.terminal/shared_prefs/terminal_settings.xml` (or use the app's settings). **Do not raise it above about 1.2 GB** without the fixes above (superseded: with `gup_retry` and huge pages, 4 GB works). To stretch RAM, use zram inside the guest (compressed swap needs no new host mappings).
- Chroot plus Termux:X11 is kept as the fallback plan only. (Superseded: since 2026-11-29 the Debian chroot is the main desktop and the VM the second option.)

**SSH into the VM without the Terminal's port forwarding:** the VM is at `10.110.139.118` on the phone's `avf_tap_fixed` interface (the host side is .120), and sshd listens on port 22 there. Run a root relay on the phone: `setsid nohup toybox nc -L -s 127.0.0.1 -p 8022 toybox nc 10.110.139.118 22 &`. Then on the PC: `adb forward tcp:8022 tcp:8022` and `ssh -i ~/.ssh/android_vm -o UserKnownHostsFile=~/.ssh/known_hosts_android_vm -p 8022 droid@127.0.0.1`. (`adb exec-out` as a ProxyCommand hangs.) `droid` has passwordless sudo.
- VM: Debian 13.7, 199 GB free disk, virtio GPU (`/dev/dri/card0`, `renderD128`), weston running as a user service (that is what the Display button shows).
- GPU acceleration flag file created: `/sdcard/linux/virglrenderer` (takes effect when the Terminal restarts).
- KDE install started as the `kde-install` systemd unit: `kde-plasma-desktop kwin-wayland xwayland mesa-utils`, without sddm. Log in `/var/log/kde-install.log`.

**Linux Terminal VM sound / SELinux**: on HyperOS the VM's sound backend `crosvm_vu_snd` is denied access to `audio_service` and related services by SELinux. When the Debian guest opens an audio stream, the backend fails and the whole VM crashes ("unrecoverable error", crosvm exit status 33). Workarounds:
- Host side: allow rules in `vm/vm-sound.sepolicy.rule`, applied live with `ksud sepolicy apply` (they survive soft reboots, not full reboots). Prepare Desktop Modus applies them as check 7 and leaves the marker `/dev/.pdm_vm_sound_rules`. More denials may show up once these are allowed; check with `dmesg | grep crosvm_vu_snd`.
- Guest side fallback: `vm/setup-vm.sh --no-sound` detaches `virtio_snd`.
- `vm/setup-vm.sh` (copied to the phone's Download folder) also repairs dpkg and sets up sshd on port 8022 with key-only login, using the key `~/.ssh/android_vm` (public key in Download/android_vm.pub). Access from the PC: `adb forward tcp:8022 tcp:8022`, then `ssh -i ~/.ssh/android_vm -p 8022 droid@127.0.0.1`.

**Known blocker (did not occur with canary 3119):** Vector issue **#996** (open). On HyperOS 4 with temp root (KSU loaded after boot), the framework may not activate or its daemon may crash. If that happens, the cause is not the reboot order; fall back to DisplayAutoRes (`wm size` via Shizuku, the original plan at the top), which needs no LSPosed at all.

Tip: a temp-root manager that handles the soft reboot explicitly (e.g. ShivamXD6's Temporary Root app) waits for Zygisk/LSPosed to load late instead of racing zygote.

## Terminal fullscreen on the monitor (2026-11-28)
- Win+= does nothing in HyperOS desktop mode. `cmd activity task resize` works only briefly: HyperOS shrinks freeform windows (freeformScale 0.7) and can put them back into its "mini window" state.
- What works: switch the existing task to real fullscreen without restarting the VM (the activity is singleTop, so the same task #N is reused):
  `su -c "am start --display 2 --windowingMode 1 -f 0x10000000 -n com.android.virtualization.terminal/.new2.ui.MainActivity"`
- The VM then reports virtio-gpu mode 1280x597 (half the window size), so Plasma is upscaled 2x and looks large and soft.

## RDP into Plasma (KRdp), set up 2026-11-28
- The Terminal's own display is limited: 1280x597 (upscaled 2x), no scroll wheel, needs ADB to go fullscreen. So we view Plasma through RDP instead, and the Terminal only hosts the VM.
- VM: `krdp` 6.3.5 is installed. User unit `app-org.kde.krdpserver.service` (wanted by plasma-workspace.target) has an override in
  `~/.config/systemd/user/app-org.kde.krdpserver.service.d/override.conf`:
  `krdpserver --plasma --virtual-monitor 2560x1440@1 --quality 90 --certificate ~/.config/krdp/krdp.crt --certificate-key ~/.config/krdp/krdp.key -u droid -p "$(head -n1 ~/.config/krdp/password)"`
  - It only starts when `~/.config/krdp/password` exists. The user creates that file; Claude never sets it.
  - Self-signed cert: `~/.config/krdp/krdp.{crt,key}`. Without `--certificate`, krdp 6.3 refuses to start, despite its --help text.
  - The virtual monitor is created only once a client connects.
- Phone: `/data/local/tmp/vmrelay.sh` now forwards 127.0.0.1:8022 -> VM:22 and 127.0.0.1:3389 -> VM:3389. The RDP app on the phone connects to 127.0.0.1:3389 as user droid. Verified 2026-11-28 with an RDP negotiation probe through the relay.
- TODO: Prepare Desktop Modus should (re)start the relay after a re-root.

## Debian chroot + Termux:X11 (started 2026-11-28)
- Rootfs: Debian 13 arm64 from images.linuxcontainers.org (build 20261118_05:24, sha256 a9ae0ee8…), unpacked to `/data/local/debian`.
  Android's toybox tar has no xz, so it was decompressed on the PC first.
- Termux:X11 nightly 20261115 (`com.termux.x11`) is installed, without the Termux app. As root, the X server starts straight from the APK:
  `CLASSPATH=$(pm path com.termux.x11|cut -d: -f2) TMPDIR=/data/local/debian/tmp app_process / com.termux.x11.CmdEntryPoint :0`
- Script: repo `chroot/debian-chroot.sh`, installed as `/data/local/debian-chroot.sh`. Always run it with `su --mount-master -c 'sh /data/local/debian-chroot.sh <mount|x11|plasma|start|stop|umount|shell|run>'`.
- PITFALL: Android's mounts are *shared* (`/dev` is shared:2). A plain `mount --bind /dev` plus a new devpts leaked into Android's own /dev/pts. Always:
  - make the chroot self-bind `--make-private`;
  - make the /dev, /dev/pts and sdcard binds `--make-slave`.
  toybox `mount` can't do this, so use `/data/adb/ksu/bin/busybox mount`.
- /data is nosuid,nodev: the chroot self-bind is remounted `suid,dev,exec` so sudo works.
- DNS: at mount time, resolv.conf is filled from `dumpsys connectivity` DnsAddresses of the active network.
- Inside: `chroot/setup-inside.sh` (policy-rc.d exit 101, aid_inet 3003 / aid_net_raw 3004 groups, user droid uid 1000 with NOPASSWD sudo, kde-plasma-desktop + kwin-x11, screen locker off).

## Monitor resolution and fullscreen (2026-11-28, Philips PHL 276E8V 4K)

- The phone picked **1920x2160@60** by itself: the largest picture at 60 Hz, but half the 4K width, so the image looks stretched. 4K is only offered at 25/30 Hz over this link.
- Preferred mode stored: `cmd display set-user-preferred-display-mode 2560 1440 60.000004 <displayId> true`; the mode-switch policy was opened up with `cmd display set-match-content-frame-rate-pref 2` (was 1).
  - The DisplayModeDirector took it (baseModeId=85), but SurfaceFlinger kept `displayManagerPolicy defaultModeId=2` (1920x2160). `cmd display disable-display/enable-display` did NOT apply it. Next try: physically replug the cable.
- **Fullscreen for everything on the monitor:** `cmd window set-display-windowing-mode -d <displayId> 1` (5 = freeform, 0 = undefined); check with `get-display-windowing-mode`. It was already 1 for this monitor.
- Screenshot of a display whose physical id is above 2^63: `screencap -d` rejects it; use `screencap -a -p /sdcard/Download/mon.png` (writes mon_0/1/2.png). From Git Bash, set `MSYS_NO_PATHCONV=1` for `adb pull`.
- The monitor shows up as display **3** this time, not 2 (display 1 is the rear screen). Scripts using `DISPLAY_ID=2` should look it up.
- **Smart Dock launch mode** (Smart Dock was dropped on 2026-11-30): `launch_mode` in its preferences is now `fullscreen` (other values: `standard` = floating, `maximized`, `portrait`); `remember_launch_mode=true` keeps a per-app choice. Its right-click menu on an app has "Launch maximized / fullscreen" too.
  - Gotcha: after `am force-stop cu.axel.smartdock` its accessibility service (`cu.axel.smartdock/cu.axel.smartdock.services.DockService`) was gone from `enabled_accessibility_services` and had to be added back (keep `com.shark.kty/com.shark.kty.PairingAccessibilityService` in the list).

## Prepare Desktop Modus: chroot desktop buttons (2026-11-29)

- New section "Debian chroot desktop" with **Start / Stop chroot desktop** and a status line; the Terminal VM button is now "Start / prepare Linux Terminal VM" under its own header.
- The app bundles `chroot/debian-chroot.sh` straight from the repo (`assets.srcDirs += ['../../chroot']`) and installs it to `/data/local/debian-chroot.sh` when it differs.
- Script changes:
  - `status` command;
  - the monitor's display id is detected automatically (falls back to the phone screen);
  - `start` moves itself into the root cgroups with oom_score_adj -900, so the desktop doesn't die with the app;
  - `stop` now ends every process inside the chroot (it used to leave dbus-daemon, plasma_session and the portals running).
- One app start left Plasma not running (the X server was fine); it could not be reproduced via `run-as` + su. The user then confirmed it works. If it happens again, check `/data/local/debian/tmp/plasma.log` and log the launch's stderr instead of `/dev/null` (debian-chroot.sh, do_plasma).

## Prepare Desktop Modus: live checklist (2026-11-29)

- Check/Prepare, the Linux Terminal VM start and the chroot start/stop all show a checklist: grey circle (waiting), spinner (running), then a mark: green check = OK, blue check = fixed, ! = needs fix, purple arrow = needs soft reboot, red cross = failed, dash = skipped. The full log is still below it.
- `Checks.run(Progress)` reports each step; titles and explanations live in `Checks.steps()`.
- The VM start is split into `vmFreeRam` / `vmLaunch` / `vmSurvivesBoot`; the chroot start into `checkInstalled` / `mount` / `x11` / `plasma` / `waitForPlasma` (waits up to 45 s for plasmashell, prints the end of /tmp/plasma.log on failure). Stop = `stop` + `verifyStopped`.
- debian-chroot.sh: `x11` and `plasma` now detach from the caller themselves (cgroup + OOM), and `x11` exits 1 if the X server socket does not appear.
- Check shows whether Prepare will soft-reboot: fixes that only take effect after a soft reboot (module flags, freeform/resizable settings, Vector scope) get status NEEDS_FIX_REBOOT (purple arrow); the summary says "Reboot needed ... for: <items>" or "No reboot needed", and the Prepare button reads "Prepare (reboot needed)".
- Layout: the whole page is one ScrollView (controls, summary, checklist, log). Checklist rows are one line (icon, title, status on the right); tap a row for details + explanation, rows that are not OK open by themselves. Log capped at 60k chars to keep the page fast.
- Tabs "Checklist" / "Log" under the summary. The log sits in its own nested scroll window, sized to the visible page height below the tabs; it follows new output unless you scrolled up in it.

## Prepare Desktop Modus 2.0: polished UI (2026-11-29, branch feature/polished-ui)

- Git repo at the project root. `stable/debug` = the debug-style UI (1.0) as it was before the redesign; `main` points to the same commit.
- Framework-only Material 3 look (no AndroidX, on purpose): colours from the wallpaper palette (`@android:color/system_*`, needs minSdk 31) in `res/values*/colors.xml`, light + dark; status hues (ok/info/warn/reboot/fail) are fixed so they never depend on the wallpaper.
- XML layouts: `activity_main.xml` (status card with Check/Prepare, soft-reboot countdown card, Linux Terminal VM card, Debian desktop card with status chip, Checklist/Log segmented tabs), `item_check.xml` (one checklist row). Styles in `styles.xml` (Btn.Filled/Tonal/Outlined/Danger/Text, Chip, Card).
- Status card states: idle, busy (spinner + "Step n of N"), ready, needs fixing, soft reboot needed (+ a note listing why), failed, no root.
- Adaptive launcher icon with a monochrome layer (themed icons): `mipmap-anydpi-v26/ic_launcher.xml`.
- Checklist titles are short; setting names moved into the row details.
- Smart Dock accessibility check fixed (the check was removed when Smart Dock was dropped on 2026-11-30): "listed in enabled_accessibility_services" is not enough. After its process dies (force-stop, crash) Android keeps it listed but unbound (sometimes under "Crashed services") and resets accessibility_enabled to 0. The check now looks at the crashed list + whether cu.axel.smartdock runs; Prepare switches the service off and on (removing and re-adding only DockService) and waits up to 8 s for it to bind.
- Checks are split into two groups (`Checks.Group`): DESKTOP (modules, updater, window settings, HyperDesktop in Vector, Smart Dock (later removed), Zygisk injected, HyperDesktop active) and TERMINAL (VM sound rules, free-RAM reserve, gup_retry, huge pages, vm_config hugepages, VM memory). Root access runs first in every run. The top card Check/Prepare cover both; the Linux Terminal card has its own Prepare (TERMINAL only, never needs a soft reboot) and a Ready / "n to fix" chip. A Terminal-only run does not reset the soft-reboot counter (`State.markAllOk` only after a full run).
- Top card Check/Prepare (and the post-soft-reboot verify) now cover only DESKTOP: the groundwork both Linux options need on the external screen. The Linux Terminal card: main button = "Prepare" (TERMINAL-only prepare) while not ready, "Start VM" when ready, "Restart VM" while the VM runs; "Stop" (closes the Terminal app, waits for crosvm_debian to exit) sits left of it and is greyed out while the VM is not running. The Debian desktop Stop is greyed out while it is stopped. On every resume the app quietly re-checks the Terminal items, crosvm and the chroot status for these cards.
- Debian desktop card: chip "Ready" (installed, stopped, desktop mode prepared) / "Not ready" (desktop mode not prepared) / "Running" / "Not installed" / "Partly running". While desktop mode is not ready and the desktop is not running, its Start button reads "Prepare" and runs the top card's desktop Prepare. Desktop readiness comes from the last run that covered the DESKTOP group (the launch check).
- Card descriptions follow the button: while it says "Prepare" the card lists in plain words what Prepare does (`vm_prepare_steps` / `chroot_prepare_steps` string arrays, shown with BulletSpan); with "Start VM" / "Start" it is one line ("Starts the Linux VM."); separate texts for running and (Debian) not installed.
- Top card: Prepare (and its spacer `prepare_gap`) is hidden after a desktop run where everything passed, so Check is full width; it comes back as soon as a desktop run finds something to fix. Debian button label: "Start chroot".
- App icon (option 7, picked 2026-11-30): original geometric white penguin (arch body, cut-out eyes, yellow beak) at the lower left, in front of a translucent white terminal box with a cut-out >_ prompt, on a vivid blue gradient (4C6FFF to 2F4BEB). Drawn on a 108 grid and scaled 2/3 around the centre so it fills the 72dp area launchers show. ic_launcher_foreground.xml (colour), ic_launcher_monochrome.xml (themed icons).
- While a card's state is not known yet (app just opened, background check still running) it shows a neutral "Checking…" chip, "Checking whether this is ready…" and a disabled "Checking…" button, instead of guessing "Prepare".
- Renamed to "Desktop Modus" (launcher name, notifications, log label). The package id stays nl.tflabs.prepare_desktop_modus so updates install over the old app and keep the KernelSU root grant.

## Desktop Modus: monitor card, tiles, shortcuts, running notification, VM health, settings (2026-11-30, branch feature/linux-controls)

- **Monitor card** (only while a monitor is connected; refreshes on plug/unplug via DisplayManager.DisplayListener): name, current mode, best mode (sharpest at 50 Hz or more), "Choose mode" list, "Use best mode", "Open apps fullscreen" switch. `Monitor.java` parses `dumpsys display` (mBaseDisplayInfo with `type EXTERNAL`) and uses `cmd display set-user-preferred-display-mode W H RATE ID true` (rate passed exactly as dumpsys prints it) and `cmd window set-display-windowing-mode -d ID 1|5`. If the picture does not change, the card says to replug the cable (SurfaceFlinger sometimes keeps the old mode). Parser tested on real dumpsys output; not yet tested with a monitor attached. (Superseded the same day: Xiaomi's SurfaceFlinger never applies `set-user-preferred-display-mode`; the card now uses the DisplayPort driver's `edid_modes`, see "Monitor resolution on HyperOS".)
- **Quick Settings tiles** "Debian desktop" and "Linux VM" (`LinuxTile$Chroot`, `LinuxTile$Vm`): tap = start (subtitle Starting… / Running / Off); tap while running = confirmation dialog, then stop. Added to the panel with `cmd statusbar add-tile 'nl.tflabs.prepare_desktop_modus/.LinuxTile$Chroot'` (and `$Vm`).
- **Launcher shortcuts** (long-press the icon): Start chroot / Start VM (`res/xml/shortcuts.xml`, extra ACTION=start_chroot|start_vm). If the app is busy (e.g. the check on opening), the action is queued and runs right after.
- **"Linux running" notification** (`LinuxNotification`, ongoing, low importance) while the Debian desktop and/or the VM run: Open desktop (re-shows Termux:X11 on the right display via `ActionReceiver`), Open Terminal, Stop (opens the app's confirmation). Updated by the app's background refresh, the tiles and after start/stop; removed when nothing runs.
- **VM health** on the Terminal card and in the notification while the VM runs: RAM locked (VmLck) of the VM size (from terminal_settings.xml, not vm_config.json, which keeps an old value), huge pages (ShmemPmdMapped), uptime, and how often gup_retry stepped in. Green check when fully locked, orange clock while still locking.
- **Settings** (gear in the header): VM memory 1–6 GB (default 4; 1 GB added for low-memory testing), free-RAM reserve 150/300/500 (≈165/330/550 MB on this 11 GB phone), check-on-open switch. `Checks.vmMemoryMib` / `Checks.watermarkScaleFactor` are now fields set by `Settings.apply()`. When check-on-open is off, the cards still check desktop mode quietly.
- App log lines also go to logcat: `adb logcat -s DesktopModus`.
- Tested 2026-11-30: tile start of the Debian desktop, notification + Stop via the app's dialog, Start VM via the shortcut path (1 GB, VmLck 1038732 kB = fully locked), card Stop. The VM setting was left at **1 GB** (the user asked to test with 1 GB because RAM was tight); set it back in Settings → Linux VM memory, then use the Terminal card's Prepare.

## GPU acceleration for the Debian desktop (2026-11-30, experimental)

- GPU: **Adreno 850** (SM8975). `/dev/kgsl-3d0` (crw-rw-rw-) is visible in the chroot. Debian's own Mesa 25.0.7 can't use it (built for the msm DRM kernel interface, not Android's KGSL, and no A850 support).
- Driver: **mesa-for-android-container** (github.com/lfdevs/mesa-for-android-container), release `mesa-27.0.0-devel-20261025-r2`, file `downloads/mesa-for-android-container/mesa-for-android-container_27.0.0-devel-20261025-r2_debian_trixie_arm64.tar.gz` (sha256 79e1aaf5a49e204fae68a5c87c76248701ba723f4349bda87d310f456c5705cf, checked; 91 entries, all under usr/). Adreno 850 support is marked experimental by its maintainer (PR #104, merged 2026-09-29).
- Install (also for the migrated phone): copy the tarball to `/data/local/debian/tmp/mesa-android.tar.gz` and `chroot/gpu-driver-install.sh` to `/data/local/debian/tmp/`, then `su --mount-master -c 'sh /data/local/debian-chroot.sh run sh /tmp/gpu-driver-install.sh'`. It backs up the 55 Debian files it overwrites to `/var/backups/mesa-debian-original.tar.gz` (once) and lists its 75 files in `/var/backups/mesa-android-files.txt`. Undo: `debian-chroot.sh gpu-driver-remove`.
- On a fresh Debian: `chroot/setup-inside.sh` installs it automatically (checksum-checked) when `/root/mesa-android.tar.gz` (the tarball, renamed) and `/root/gpu-driver-install.sh` sit next to it in the chroot, and turns the GPU switch on.
- Results: `vulkaninfo` → Turnip on "Adreno (TM) 850", Vulkan 1.4; `glxinfo` (with `MESA_LOADER_DRIVER_OVERRIDE=kgsl`) → OpenGL 4.6 on the Adreno. glxgears fullscreen, uncapped: ~240 FPS on the GPU vs ~100 FPS software (llvmpipe).
- **KWin's GPU compositing shows every window black** on Termux:X11 with this driver (even software-rendered ones; title bars draw). With compositing off (`KWIN_COMPOSE=N`) the desktop and GPU apps draw correctly. That was the default GPU environment at this point (replaced below, and fixed for good by the dmtfp GLX shim on 2026-12-01): `MESA_LOADER_DRIVER_OVERRIDE=kgsl KWIN_COMPOSE=N` (no transparency/blur/animations while on). Tried without effect: `FD_MESA_DEBUG=noubwc`, `MESA_DRI3_DISABLE_PRESENT_WAIT_FENCE=1`, Zink with `TU_DEBUG=noubwc`.
- Switch: `debian-chroot.sh gpu on|off|status` (flag file `/data/local/debian/etc/desktop-modus/gpu`; a first line of VAR=value words in it overrides the default env, for experiments). App: "GPU acceleration (experimental)" switch on the Debian card, shown only when the driver is installed; applies at the next desktop start. `status` now also prints `gpu=on|off|unavailable`.
- **plasmashell killed after drag selections (solved 2026-11-30):** not the GPU. Found with `chroot/gpu-debug.sh` (private ftrace instance: SIGKILL with kernel stack trace, a kprobe on `__arm64_sys_prlimit64`, memory/GPU samples). The stack showed `posix_cpu_timers_work` (CPU-time limit enforcement), and the probe caught plasmashell's own thread **`module-rt`** (PipeWire's realtime module, loaded by Plasma's media features) setting **RLIMIT_RTTIME to 0/0**, because RealtimeKit doesn't run in the chroot. The kernel then SIGKILLs the process (code 128, from the GPU submit thread). Fix: `~droid/.config/pipewire/client.conf.d/90-desktop-modus-no-rt.conf` with `context.properties = { module.rt = false }` (added to `chroot/setup-inside.sh`). Confirmed by the user: drag selections no longer kill it, with the whole desktop on the GPU. (The earlier `QT_QUICK_BACKEND=software` workaround is no longer used.)
- Default GPU env (2026-11-30, later; KWin's part superseded by the dmtfp GLX shim, 2026-12-01): `MESA_LOADER_DRIVER_OVERRIDE=kgsl DESKTOP_MODUS_KWIN_SOFTWARE=1`. KWin's GPU compositing still shows every window's contents black (GLX; forcing `KWIN_COMPOSE=O` or EGL makes KWin exit; Zink fails too). KWin compositing on **llvmpipe** while Plasma and the apps draw on the GPU works, shadows and effects included. `debian-chroot.sh` installs `/usr/local/bin/kwin_x11` (a wrapper: with DESKTOP_MODUS_KWIN_SOFTWARE=1 it sets LIBGL_ALWAYS_SOFTWARE=1 and drops the kgsl override, then execs /usr/bin/kwin_x11); plasma_session starts the window manager by name via PATH, where /usr/local/bin comes first. Test KWin variants live with `kwin_x11 --replace` (session env from plasmashell's /proc/PID/environ) and screenshots via `spectacle -b -n -f -o FILE`.
- `chroot/gpu-debug.sh start [FD_MESA_DEBUG flags]` / `stop`: debug harness (restarts plasmashell on the GPU with Mesa debug output, SIGKILL trace with kernel stacks, samples). Logs in /data/local/tmp/gpu-debug/. For the prlimit probe: `echo "p:gpudbg_prlimit __arm64_sys_prlimit64 pid=+0(%x0):s32 res=+8(%x0):u32 newptr=+16(%x0):x64 cur=+u0(+16(%x0)):u64 max=+u8(+16(%x0)):u64" >> /sys/kernel/tracing/kprobe_events` and enable it in the instance.
- Script fix: "is Plasma running" used `pgrep -f plasmashell`, which also matched any command line containing the word; now it only counts a plasmashell whose root is the chroot (`plasma_running`).
- KDE Bluetooth loop (fixed 2026-11-30): kded6's bluedevil module kept activating `org.bluez.obex`; obexd failed without BlueZ in the chroot, about once a second (dbus-daemon SIGKILLing the activation children, obexd zombies in dmesg). Disabled permanently with `[Module-bluedevil] autoload=false` in `~droid/.config/kded6rc` (also in `chroot/setup-inside.sh`); unloaded from a running session with `qdbus6 org.kde.kded6 /kded org.kde.kded6.unloadModule bluedevil`. Verified: 0 obex activations in 10 s afterwards. The chroot has no Bluetooth anyway (Android owns the radio).

## Charge limit 80% (2026-11-30)

- Xiaomi's charger driver (mca, `/sys/class/xm_power`) has `charger/smart_charge/soc_limit`: writing 80 makes the `soc_limit` vote in `charger/charge_interface/charge_enable` turn charging off (cable "buck" and wireless "wl_quick") once the battery is at/above 80 %; 0 = no limit. Tested at 88 %: current went from -890 mA to ~0 (phone runs from the charger; status still reads "Charging").
- Not persistent: the driver forgets it at every boot. App: Settings → "Limit charging to 80%" (default off, `Battery.java`). Re-applied by the app's background refresh (app start / return) and by BootReceiver after BOOT_COMPLETED (soft reboot keeps root). After a full reboot: applied at the first app start after re-rooting.
- Other controls seen there (unused): `smart_batt`, `smart_night` (HyperOS battery protection / night charging), `charger_common/debug_ctrl` (also has a soc_limit field).
- Not yet observed: whether it resumes charging when the battery drops well below 80 % while plugged in (driver hysteresis), and whether HyperOS resets the value on replug.

## Battery card and shared clipboard (2026-11-30)

- **Battery card** ("Phone" section in the app): live every 3 s while the app is visible, on its own thread (`Battery.read`, one root call): level, temperature, battery voltage, watts into/out of the battery (current_now is negative while charging on this phone), charger name from `usb/type` (USB_DCP = basic charger, PD/PPS/HVDCP = fast), charger watts (usb voltage × current), 80 % limit state (the driver's soc_limit vote in charge_enable), and a warning for plain 5 V chargers (quick_charge_type 0).
- **Clipboard Android <-> Debian**: Termux:X11 syncs it itself (`clipboardEnable=true` in /data/data/com.termux.x11/shared_prefs/com.termux.x11_preferences.xml, already on). Android only lets the foreground app touch the clipboard, so it syncs while the Termux:X11 desktop is the active window. `dumpsys clipboard` doesn't show contents, so test by hand. KDE side readable with `qdbus6 org.kde.klipper /klipper org.kde.klipper.klipper.getClipboardContents` (no xclip in the chroot).

## Monitor resolution on HyperOS (2026-11-30)

**Why "Choose mode" did nothing:** Xiaomi's SurfaceFlinger (`/system_ext/lib64/libsurfaceflinger.so`) refuses every mode change for an external display, with no setting to turn that off:
- `setDesiredDisplayModeSpecs` logs "Attempt to set desired display modes for external display" and returns INVALID_OPERATION when the connection type is External.
- `setDesiredMode` has a second check ("Attempted to set desired mode for external display").
- So `cmd display set-user-preferred-display-mode` is stored (`userPreferredModeId`) but never reaches the monitor; a replug brings back the phone's own pick (1920x2160@60, a half-width picture-by-picture mode on the Philips).
- `service call SurfaceFlinger 1035` (debug "force mode") is refused by QtiSurfaceFlingerExtension ("Switching to config:N is not supported").
- Qualcomm's `vendor.qti.hardware.display.config.IDisplayConfig/default` accepts `setActiveConfig` (code 6, args `i32 dpy i32 config`; dpy 1 = built-in, 2 = external, 4 = rear screen; 4 = getConfigCount, 5 = getActiveConfig, 7 = getDisplayAttributes(config, dpy)), but the picture doesn't change and a replug resets it.

**What works: the Qualcomm DisplayPort driver's debugfs controls.**
- `mount -t debugfs debugfs /sys/kernel/debug` (not mounted by default; needs `su --mount-master`).
- `/sys/kernel/debug/drm_dp/edid_modes`: reading lists the monitor's EDID modes (`2560x1440 60 0 2720 1481 241500 0x5`). Writing `"W H HZ 0"` makes the driver offer only that mode; `"0 0 0 0"` clears it.
- Software replug: `echo 0 > hpd; sleep 2; echo 1 > hpd`. Android then sees a monitor with just that one mode (display id stays the same). A physical replug keeps the setting too.
- Lost at reboot. The app saves the choice per monitor name and re-applies it once per boot when the monitor is connected (`Monitor.enforce`).
- In the app: Monitor card → Choose mode (lists the EDID modes; "Let the phone choose" clears it). "Best mode" now skips modes with a different shape than the native one (e.g. 1920x2160 on a 16:9 screen).
- **Binary patch alternative (2026-11-30, tested: does NOT work):** `sf-external-modes/` holds a KernelSU module that bind-mounts a patched `libsurfaceflinger.so` without Xiaomi's 3 external-display checks (10 instructions; see its README). It has its own `post-fs-data.sh` mount, because KernelSU 3.3.1 doesn't mount module `system/` files. It takes effect at the soft reboot after re-rooting (a soft reboot restarts SurfaceFlinger; a zygote restart doesn't). It does nothing if the stock library's sha256 changes. If it works, Android's own `set-user-preferred-display-mode` should apply without the edid_modes/hpd trick. The app is unchanged. Result: SurfaceFlinger now accepts the request, but Qualcomm's HWC rejects `setActiveConfig` for the DP display (BAD_CONFIG, "HWC Display 1 is not registered"). DisplayManager then reports 2560x1440 while SurfaceFlinger and the monitor stay on 1920x2160, which is worse than Xiaomi's clean refusal. The edid_modes + hpd method remains the only working one.

## Smart Dock dropped, fullscreen switch fixed (2026-11-30)
- Smart Dock is no longer used: its two checks are gone from the app, its accessibility service was removed from `enabled_accessibility_services` (the shark.kty pairing service stays), and the package is disabled with `pm disable-user --user 0 cu.axel.smartdock`. Still installed; undo with `pm enable cu.axel.smartdock`. The Debian desktop is opened only through the app (Termux:X11 on the monitor).
- "Open apps fullscreen" switched itself off because Android 17 prints `display windowing mode=fullscreen for displayId=2` (a name, not a number) and the app took the trailing display id as the mode. `Monitor.parseWindowingMode` now reads the name; `setFullscreen` fails if the read-back doesn't match. Both fullscreen (1) and freeform (5) apply on the monitor, even with `enable_freeform_support=0`.

## Phone gestures broken while the monitor is connected (fixed 2026-11-30)
- Cause: MIUI Home runs both the phone's launcher and the monitor's desktop (`com.miui.home/.launcher.SecondaryDisplayLauncher`) in one process. Android gives that process the configuration of its most recently resumed activity, so with the monitor desktop active the whole process had the monitor's config (2560x1440, 149 dpi, landscape, -touch). MIUI Home's back-gesture stubs and swipe-up monitor then used the monitor's geometry (right back area at x 1377-1440 on a 1208-wide phone) and recomputed the gesture regions about 1,900 times a minute.
- Fix: `pm disable --user 0 com.miui.home/com.miui.home.launcher.SecondaryDisplayLauncher` (persists across reboots; undo with `pm enable`). After that, MIUI Home's config went back to 1208x2624 and the recomputing stopped. The monitor has no Android home screen any more; Termux:X11 is opened from the app.
- No HyperOS setting does this; it's a root-only component switch. The app now does it as a Desktop check ("Phone gestures with the monitor", `Checks.checkMiuiHomeMonitor`), so Check/Prepare and the Debian desktop's Prepare apply it. It needs no soft reboot. The check is OK if the component is disabled or doesn't exist in this MIUI Home version.
- If a monitor home is wanted later, use a launcher in a different app/process (e.g. Taskbar by farmerbb), so MIUI Home stays phone-only. Android only picks a monitor home automatically from the default home app's package or the system's secondary-home package.

## Taskbar as the monitor's desktop (2026-11-30; dropped from the app 2026-12-01, see "Taskbar dropped from the app")
- Taskbar (farmerbb, `com.farmerbb.taskbar` 6.2.2-r2) from F-Droid: `downloads/com.farmerbb.taskbar_208.apk` (sha256 58dc239c…e509d9, F-Droid signature). Installed with root `pm install`.
- MIUI Home stays the phone's default home (gestures). Android only picks a monitor home from the default home app (or the system's secondary-home package), so Taskbar's `SecondaryHomeActivity` (disabled in its manifest until desktop mode is turned on) is enabled with `pm enable` and started by the app: `am start --display <id> -n com.farmerbb.taskbar/com.farmerbb.taskbar.activity.SecondaryHomeActivity`. Taskbar then turned on its own `desktop_mode` pref.
- Permissions it needs, granted with root: `pm grant ... WRITE_SECURE_SETTINGS`, `appops set ... SYSTEM_ALERT_WINDOW allow`, `appops set ... GET_USAGE_STATS allow`.
- App: Monitor card button "Open Taskbar" (only if installed; `Monitor.openTaskbar`) and the Desktop check "Taskbar for the monitor" (`Checks.checkTaskbar`, OK when not installed).
- Not caused by Taskbar but seen while testing: MIUI Home's `MiuiTaskbarNavWindow_2` (a 1 px nav window at the bottom of the monitor) relayouts about 62 times a second, with or without Taskbar. Not investigated yet.

## Window controls on the monitor: Monitor Caption module (2026-11-30)
- HyperOS's floating-window captions can't be moved, maximized or closed on the monitor: Xiaomi's freeform gesture listeners exist only on display 0 and 1. Its floating windows are also drawn at a "freeform scale" of 0.7.
- Stock Android desktop mode (`persist.wm.debug.desktop_mode_enforce_device_restrictions=false`) was tried and reverted: HyperOS still used its own caption, and SystemUI's `DesktopWallpaperActivity` on the monitor gave SystemUI the monitor's configuration (tiny phone status bar).
- Working solution: Vector module `monitor-caption/` (`nl.tflabs.monitorcaption`, scope System UI). It sends windows on external displays to AOSP's `CaptionWindowDecorViewModel` (back/minimize/maximize/close, drag, resize) and resets the freeform scale to 1.0. Details, install and off switch are in `monitor-caption/README.md`; phone changes with undo commands are in `phone-state/CHANGES.md`.
- The monitor is back in freeform windowing mode, so maximized windows keep the title bar. Since v1.1 the module also hides the Android status bar on the monitor, so title bars at the top edge are clickable. Note: the app's "Open apps fullscreen" switch sets fullscreen mode, which hides the title bar on maximized windows.
- **Settings → External display → Restore stock / Re-apply** (`MonitorPatches.java`, 2026-11-30). Restore undoes all monitor patches:
  - saved resolutions plus the driver filter (`0 0 0 0` + replug);
  - monitor windowing mode back to 0;
  - `pm default-state` for MIUI Home's `SecondaryDisplayLauncher` and Taskbar's `SecondaryHomeActivity`;
  - Taskbar's `WRITE_SECURE_SETTINGS` revoked and its appops set back to default;
  - Monitor Caption disabled in Vector;
  - then a SystemUI restart.

  (The Taskbar steps were removed on 2026-12-01, together with Taskbar support.) It also sets the `stock_monitor` flag, so the Desktop checks for MIUI Home and Taskbar stop re-applying. Re-apply clears the flag, puts back everything except a fixed resolution, enables the module and restarts SystemUI. Smart Dock and the earlier desktop settings are not touched. The commands were checked on the phone; the full cycle has not been run yet.
- **Heat with a monitor connected (fixed 2026-11-30):** two HyperOS loops ran while a monitor was connected.
  - A display-mode retry loop, about 1000/s: Xiaomi's rollback in LocalDisplayAdapter (`ro.vendor.mi_sf.smart_display_mode_fast_switch`) plus Xiaomi's SurfaceFlinger refusing every external mode request.
  - MIUI Home's 1 px monitor navigation window relayouting about 65/s.

  Monitor Caption v1.4 fixes both in system_server (scope System Framework). Window corners are also set there now, so they survive soft reboots. After the fix: thermal status 0 (was 3), system_server about 7% CPU (was 60%). The app gained a corner-radius setting and a Desktop check for the module (enabled, both scopes, radius).
- **Termux:X11 extra-keys bar (2026-11-30):** `show_viewer` in `chroot/debian-chroot.sh` hides it (`showAdditionalKbd=false`) when the viewer opens on a monitor, and shows it on the phone.
  - Do NOT use the live `com.termux.x11.CHANGE_PREFERENCE` broadcast for this. Changing the value while the viewer runs makes Termux:X11 recreate its activity, and it then stops drawing the X cursor; clicks still work.
  - Instead, only when the stored value is wrong: `am force-stop com.termux.x11` (only the viewer; the X server is a separate root `app_process` and keeps running), rewrite the preferences XML with `cat >` (keeps owner and label), then `am start`.
- **Chroot DNS (fixed 2026-11-30):** the browsers had no internet because `/etc/resolv.conf` got the Wi-Fi's IPv6-only DNS servers (`2a02:498:ffff:f000::2/::3`), and IPv6 does not work from the chroot (its sockets aren't routed by netd); IPv4 works. `write_dns` in `chroot/debian-chroot.sh` now writes the active network's IPv4 DNS plus 1.1.1.1 and 8.8.8.8, with `options timeout:2 attempts:2`. It also adds `precedence ::ffff:0:0/96 100` to `/etc/gai.conf` so IPv4 is preferred. It runs at mount, at every viewer open, and as `debian-chroot.sh dns`.
- **GPU speed check (2026-11-30):** Debian apps render on the GPU (zink on Turnip, Adreno 850). Two things slow it down:
  - KWin composites in software (`DESKTOP_MODUS_KWIN_SOFTWARE=1`), about 30% of a core at 2560x1440. (Fixed 2026-12-01: KWin now composites on the GPU through the dmtfp GLX shim.)
  - Thermal mitigation still capped the GPU at 693 MHz (`thermal_pwrlevel` 11 of 0..25; max 1450 MHz) after the heat loops were fixed and the thermal status was back to 0.
- **Keys to the X session (2026-12-01, first approach; did not work on HyperOS, replaced by the second approach below):** to send Alt, Ctrl, Alt+Tab and Meta to Debian instead of Android, Termux:X11's `KeyInterceptor` accessibility service (`com.termux.x11/com.termux.x11.utils.KeyInterceptor`) takes key events before Android's shortcut handling, but only while Termux:X11 has focus. `show_viewer` runs `ensure_key_interceptor` (grants `WRITE_SECURE_SETTINGS`, enables the service, keeps the pairing service) and sets `enableAccessibilityServiceAutomatically=true`, so Termux:X11 re-enables it itself. `set_extra_keys` became `set_x11_prefs name=value ...` (same viewer-restart approach, no live CHANGE_PREFERENCE).
- **Taskbar dropped from the app (2026-12-01):** only Termux:X11 fullscreen is used on the monitor. The Desktop check "Taskbar for the monitor", the Monitor card's "Open Taskbar" button and the Taskbar steps in Restore stock / Re-apply are gone. The Taskbar app itself and its setup (changes #7/#8 in `phone-state/CHANGES.md`) are still on the phone until it is uninstalled (`pm uninstall com.farmerbb.taskbar`).
- **Chromium in the chroot (2026-12-01):** it would not start ("No usable sandbox!"). The namespace sandbox is impossible because `unshare -U` fails with EINVAL for a process in a chroot. The setuid sandbox works because the chroot's bind mount `/data/local/debian` is not `nosuid` (only `/data` is). Fix: `apt-get install chromium-sandbox` (also in `chroot/setup-inside.sh`). Chromium then runs on the GPU. The `XFree86-VidModeExtension missing` and `ZINK: vkGetCalibratedTimestampsEXT failed` messages are harmless.
- **KWin on the GPU retested (2026-12-01): still not usable.** Tested live with `kwin_x11 --replace` in the running session, each time with a screenshot, then restored the wrapper (software) KWin:
  - kgsl GLX (`MESA_LOADER_DRIVER_OVERRIDE=kgsl`);
  - Zink (`MESA_LOADER_DRIVER_OVERRIDE=zink`, renderer "zink Vulkan 1.4 (Adreno 850)");
  - kgsl with `LIBGL_DRI3_DISABLE=1`.

  Each time KWin runs and reports "Compositing is active", but every window's contents (and the wallpaper) stay black; only decorations draw. It is most likely texture-from-pixmap of Termux:X11 window pixmaps failing with this driver. Plasma 6 on X11 has no XRender/QPainter compositing backend, so the options stay: KWin on llvmpipe (current default, about 4% CPU idle, more while animating) or compositing off (`KWIN_COMPOSE=N`: no shadows/transparency/animations, lowest CPU). (Superseded later that day: the cause was confirmed and fixed, see "KWin on the GPU: fixed with the dmtfp GLX shim".)
  - A test KWin needs the session's `DBUS_SESSION_BUS_ADDRESS` (copy it from plasmashell's environ), or it can't reach kglobalaccel.
- **Alt+Tab / Win to Debian (2026-12-01, second approach):** Termux:X11's KeyInterceptor accessibility service did not work on HyperOS. Xiaomi's log (`MiEvent 907002005`) showed every key reaching it with `timeOut` of 500+ ms, so Android passed the keys on anyway (recents opened). Android 17's `KeyGestureController.interceptKeyBeforeDispatching` skips Meta shortcuts when `shouldInterceptShortcuts(focus)` is true (window flag + OVERRIDE_SYSTEM_KEY_BEHAVIOR_IN_FOCUSED_WINDOW), and skips the after-capture stage (Alt+Tab = `case 61`) when `canFocusedWindowCaptureKeys(focus)` is true (input feature + CAPTURE_KEYBOARD). Monitor Caption v1.6 returns true from both for windows owned by `persist.sys.monitorcaption.keyapps` (default `com.termux.x11`). Xiaomi's own keyboard handling (`MiuiKeyInterceptExtend`, `handleMetaKey`) is tablet-only and not involved. The start script now removes the KeyInterceptor service instead of enabling it.
- **Phone keyboard while the monitor's keyboard is connected (2026-12-01): tried and undone at the user's request.** Android hides the on-screen keyboard while a hardware keyboard is connected (`show_ime_with_hard_keyboard=0`, kept). Setting it to 1 would bring the phone keyboard back (and Termux:X11's `showIMEWhileExternalConnected=false` would keep it off the monitor); there is no CLI for a per-display IME policy on this build.

## Keyboard shortcuts into Debian (Alt+Tab, Win)

Four layers took keys away from Termux:X11 on the monitor:
1. Android 17 `KeyGestureController` (Meta shortcuts, Alt+Tab after key capture). Monitor Caption v1.6 makes `shouldInterceptShortcuts` / `canFocusedWindowCaptureKeys` true for `persist.sys.monitorcaption.keyapps` (default com.termux.x11).
2. HyperOS `BaseMiuiPhoneWindowManager.interceptKeyBeforeDispatching` (`handleAltTab` → Xiaomi recents). Monitor Caption v1.7 returns "not consumed" there for modifier keys and Alt/Ctrl/Meta combos when a key app has focus (home/back/power/volume excluded).
3. The HyperDesktop LSPosed module (`io.maurizio.hyperdesktop.AltTabHooks`, hook on `interceptKeyBeforeQueueing`): its "Desktop keyboard shortcuts" (Alt+Tab switcher, Alt+F4, Win+D, Win+1-9, ...) consume keys before any policy. Turned off with HyperDesktop's `shortcuts=false` (its prefs live under `/data/misc/<random>/prefs/io.github.the_marox.hyperdesktop/settings.xml`). Telltale in logcat: `input_cancel ... reason=inbound event was dropped because the policy consumed it` plus `HyperDesktop: [alttab] nuova sessione`.
4. KDE itself: in the chroot nothing D-Bus-activated `kglobalacceld` (no service file; normally systemd's plasma-kglobalaccel.service starts it), so KWin's shortcuts were stored as "none" in `kglobalshortcutsrc`. `debian-chroot.sh` now installs `org.kde.kglobalaccel.service` and repaired the file once. Note: Win+Tab has no default action in Plasma 6; Win+W is Overview.

## Monitor Caption bundled in the app

- `prepare-desktop-modus/settings.gradle` has `includeBuild('../monitor-caption')`. The app's `bundleMonitorCaption` task (runs before `preBuild`) builds `:module:assembleDebug` and copies the APK to `app/build/generated/captionAssets/monitor-caption.apk`, which is an assets dir. So `./gradlew :app:assembleDebug` in prepare-desktop-modus builds both.
- At startup the app extracts it and reads its versionCode (`MonitorPatches.captionApkPath` / `captionBundledVersion`).
- The Desktop check "Monitor Caption module" (part of the global Prepare) installs it when it is missing or has a lower versionCode: root copies it to `/data/local/tmp`, then `pm install -r`. It then enables it in Vector with scopes System UI + System Framework. FIXED with a soft reboot needed. Settings > Re-apply also installs it if missing. With "Restore stock" active, nothing is installed.
- Bump `versionCode` in `monitor-caption/module/build.gradle` for every module change, or phones that already have it won't be updated.

## Monitor modes on the Monitor card

- Once a mode is chosen, `drm_dp/edid_modes` lists only that mode. So `Monitor.read` builds the list from the monitor's EDID (`/sys/class/drm/card*-DP-*/edid`): detailed timings (base block and CEA extension), CEA video codes, and standard timings. It drops modes under 1280x720 and modes whose pixel clock × 24 bpp exceeds the link (DPCD max rate × max lanes × 0.8).
- Choosing the mode that is already active only saves it, with no hpd re-plug (re-plugging knocks Termux:X11 off the monitor).
- Philips 276E8V through the VIA Labs USB-C hub: the hub's DP sink reports DPCD 1.2, HBR2, **max 2 lanes** (`0000: 12 14 c2`), so 8.64 Gbit/s: 4K only at 30/25/24 Hz, 1440p and 1080p at 60. The hub's USB runs at USB 2.0 only (no SuperSpeed devices on the 10 Gbit/s bus). The kernel log line `msm-dp-info ... LINK: link_rate=540000, lanes=2` shows the trained link.
- Forcing 4 lanes does not work with this hub: `drm_dp/lane_count` accepts 4 but the link trains min(override, sink max lanes = 2). `force_multi_func` (N) can only force the 2-lane DP + USB split, not 4 lanes. 4K60 needs a 4-lane sink: a direct USB-C to DisplayPort cable, or a dock with a 4-lane / DSC DP receiver.
- 4K60 EDID injection (`drm_dp/edid` accepts a 256-byte hex EDID, sent to the DCP firmware) does not help either: the DCP sets the lane count from the sink/alt-mode (2) and prunes modes that do not fit. So no software route to 4K60 with this hub.

## KWin on the GPU: fixed with the dmtfp GLX shim (2026-12-01)

- **Cause of the black windows:** KWin (X11) composites by binding every window pixmap as a GL texture (GLX_EXT_texture_from_pixmap). Mesa's GPU drivers (kgsl and Zink) do that through DRI3 `BuffersFromPixmap`, which hands the pixmap's buffer to the GPU. Termux:X11 implements DRI3 only one way: clients can give it buffers, but it answers `BuffersFromPixmap`/`BufferFromPixmap` with **BadPixmap** (error 4) for every pixmap, and `DRI3Open` fails too. Mesa then leaves the texture without an image: black with Zink, white/ignored with kgsl. llvmpipe works because it copies the pixmap with XGetImage. This Mesa build ignores `LIBGL_DRI3_DISABLE`.
- **Test tools** in `chroot/gpu-tests/`:
  - `tfp-test.c` binds red pixmaps (24/32-bit, odd size, orientation, partial redraw plus re-bind, Composite window pixmap) and reads them back through an FBO.
  - `dri3-probe.c` shows what the X server returns for DRI3 pixmap export.
  - Build in the chroot with gcc (commands in the file headers).
- **Fix: `chroot/glx-tfp-shim/libGLX_dmtfp.c`.** It is a glvnd GLX vendor library that wraps Mesa's `libGLX_mesa.so.0`; glvnd loads it with `__GLX_VENDOR_LIBRARY_NAME=dmtfp`.
  - Every GLX call goes through to Mesa unchanged, except `glXCreatePixmap`/`DestroyPixmap` (bookkeeping, plus a Damage object per pixmap) and `glXBindTexImageEXT`.
  - On bind, it calls Mesa's bind, then copies only the rectangles damaged since the last bind (XShmGetImage on its own X connection) into the bound texture with glTexSubImage2D. The first bind into a texture copies the whole pixmap.
  - Drawing into a Composite-redirected window is reported to its window pixmap's Damage objects, so window pixmaps work.
  - KWin must re-bind on every change: kwinrc `GLStrictBinding=true`, `GLStrictBindingFollowsDriver=false`. The wrapper sets both.
  - Env: `DMTFP_DEBUG=1` prints stats every 10 s; `DMTFP_FULL=1` disables damage tracking.
- **Installed:** `/usr/local/lib/aarch64-linux-gnu/libGLX_dmtfp.so.0`. `setup-inside.sh` builds it on a fresh Debian when `/root/libGLX_dmtfp.c` is present and GPU acceleration is on. `debian-chroot.sh`'s `kwin_x11` wrapper uses it whenever the GPU is on and the shim exists; otherwise, or with `DESKTOP_MODUS_KWIN_SOFTWARE=1`, KWin composites on llvmpipe.
- **Results (phone screen, 1208x2624, scrolling Discover for 10 s, CPU of KWin + X server):**

  | KWin compositing | KWin | X server | Total |
  |---|---|---|---|
  | llvmpipe | 11% | 6% | 17% |
  | GPU, full copies | 9% | 11% | 20% |
  | GPU, damage-tracked copies | 2% | 4% | 6% |

  About 1 ms of copying per bind, and about half of the binds find nothing changed. `qdbus6 org.kde.KWin /KWin supportInformation` reports "Compositing is active, OpenGL, Adreno (TM) 850".

## Hardware video decoding: V4L2 and VA-API through termux-va (2026-12-01)
- The Snapdragon video decoder is reachable from the chroot as V4L2 M2M (`/dev/video32` = `msm_vidc_decoder`). ffmpeg `h264_v4l2m2m`/`hevc_v4l2m2m`/`vp9_v4l2m2m` and mpv `--hwdec=v4l2m2m-copy` work without anything extra: 1080p H.264/HEVC bit-exact, ~13x less CPU than software.
- VA-API (what Firefox/Chromium use) needs **termux-va** (github.com/lfdevs/termux-va, 0.1.0): an Android-side daemon that feeds Mesa's `termuxva` VA driver through MediaCodec. It's a Termux .deb but only needs system libs (`libmediandk`, `libbinder_ndk`), so it runs without the Termux app, as root. To bundle it: unpack the .deb (`downloads/termux-va/termux-va_0.1.0_aarch64.deb`, an ar archive with `data.tar.xz`) and put `termux-va` and `tva-probe` from `data/data/com.termux/files/usr/bin/` in `downloads/termux-va/bin/`; the `bundleTermuxVa` Gradle task checks their sha256 and adds them to the app's assets.
- The app installs them to `/data/local/termux-va/`; `debian-chroot.sh` starts the daemon with Plasma when the GPU is on (`tva start|stop|status`), socket in the chroot's `/tmp/termux-va/` (the driver's default path: no bind-mount, no socket env). `tva-probe <sock> 3000` exit 0 = healthy. Gotcha: start it with only the daemon backgrounded; `( cd x && setsid daemon & )` keeps a shell waiting on it, which holds the caller's (adb / the app's su) output open.
- Launchers (`install_video_accel`, only while VA-API can work): `desktop-modus-va <cmd>` sets the client env (`LIBVA_DRIVER_NAME=termuxva TERMUX_VA_BRIDGE=1 TERMUX_VA_GPU_BACKEND=kgsl TERMUX_VA_X11_DRI3=1 LD_PRELOAD=libtva_drm_shim_wayland.so`, plus `TERMUX_VA_DISABLE_H264=1 TERMUX_VA_DISABLE_AV1=1`); `mpv` wrapper (OpenGL output + `mpv-hwdec.lua`: HEVC/VP9 -> vaapi, H.264 -> v4l2m2m-copy, AV1 software, unless the user sets hwdec); `firefox-esr` wrapper (`MOZ_DRM_DEVICE=/dev/kgsl-3d0`) + its menu entry + default prefs (`media.hardware-video-decoding.force-enabled`, `gfx.webrender.all`, `widget.dmabuf.force-enabled`, `layers.acceleration.force-enabled`, `media.av1.enabled=false` so YouTube sends VP9). The guide also sets `MOZ_FAKE_NO_SANDBOX=1` and `security.sandbox.gpu.level=0`; left out until a test shows Firefox needs them.
- ffmpeg by hand: `desktop-modus-va ffmpeg -vaapi_device /dev/kgsl-3d0 -hwaccel vaapi -hwaccel_output_format vaapi -i in.mp4 ...`. `vainfo` (no args) hangs / `--display drm` fails; ffmpeg is the real test.
- Results (1080p30, 300 frames, `chroot/gpu-tests/va-check.sh`): HEVC, VP9, H.264 Baseline, H.264 Main/High **without B-frames**: all bit-exact vs software, 0.5-1.5 s per 10 s clip. **H.264 with B-frames and AV1 stall** after 1-2 frames (daemon: "failed to send format descriptor"; same as termux-va issue #4), and ffmpeg then deadlocks (ignores SIGTERM; use `timeout -s KILL`). `TERMUX_VA_PIPELINE_DEPTH=1` doesn't help. Hence the DISABLE vars above (VA init then fails in 0.2 s instead). FFmpeg has no V4L2 AV1 decoder.
- mpv: `--hwdec=vaapi --vo=gpu --gpu-api=opengl` works zero-copy (`VO: [gpu] 1920x1080 vaapi[nv12]`), HEVC 8 s clip: 1.0 s user + 0.5 s sys (vaapi-copy 1.8 + 0.5; software ~2.9 s user per 8 s). Picture and Firefox not yet checked on the monitor.
- Chromium under Termux:X11 flickers/stalls with termux-va (issue #4); the maintainer recommends Firefox, so Chromium gets no launcher.
