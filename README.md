# Desktop Modus

**A real Linux desktop on an external monitor, driven from a rooted Android phone.**

Plug a USB-C monitor, keyboard and mouse into the phone, tap **Start**, and a full KDE Plasma
desktop (Debian 13) opens on the monitor, with GPU acceleration, hardware video decoding and
your keyboard shortcuts going to Linux instead of Android. Desktop Modus is the Android app that
prepares the phone for this, starts and stops the Linux side, and keeps an eye on it.

[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
![Android 17](https://img.shields.io/badge/Android-17-3DDC84.svg)
![Root: KernelSU](https://img.shields.io/badge/root-KernelSU-orange.svg)
![Tested on: Xiaomi 18 Pro Max, HyperOS 4](https://img.shields.io/badge/tested%20on-Xiaomi%2018%20Pro%20Max%20%C2%B7%20HyperOS%204-ff6900.svg)

**Tested on:** Xiaomi 18 Pro Max (model 2611FPNFAG) with **HyperOS 4** (Android 17), rooted
with KernelSU. That is the only device and system this has run on.

> [!WARNING]
> The app changes system settings, loads a kernel module, installs an LSPosed (Vector) module
> and mounts a Linux system on the phone. Much of it depends on how HyperOS 4 works on this
> phone. Read what it does before you run it on anything else. Use at your own risk.

## About temporary root

The phone this was built on has **temporary root**: root is set up again after every full
reboot, and a full reboot starts the stock kernel without it. This repository does not contain
or describe how that root is obtained; it starts from a phone where KernelSU already works. The
app is designed around it:

- **Only soft reboots.** A soft reboot restarts Android but keeps the kernel, and with it root.
  The app never fully reboots or powers off the phone, and its root shell refuses commands that
  could (`RootShell`).
- **Run Check after every re-root.** Some settings only live in the running kernel: the
  `gup_retry` module, the VM's SELinux rules, huge pages, the free-RAM reserve, the charge limit
  and the monitor's resolution filter. Check shows what's missing and Prepare puts it back.
  After a soft reboot that Prepare started, a notification takes you straight to the check.
- **System updates stay blocked.** An over-the-air update could remove the way root is obtained,
  so the app keeps HyperOS's updater suspended.

On a phone with permanent root everything works the same; the re-applying just becomes routine.

## What you get

### Two ways to run Linux

| | **Debian desktop** (main) | **Linux Terminal VM** |
|---|---|---|
| What | Debian 13 + KDE Plasma (X11) in a chroot at `/data/local/debian` | Android's own Linux Terminal app (AVF virtual machine) |
| Shown with | Termux:X11, fullscreen on the monitor | The Terminal app (or RDP into Plasma in the VM) |
| Speed | Native: runs on the phone's kernel, GPU and video decoder | Virtualized |
| The app does | Mount, start X11 + Plasma, stop, GPU switch | Crash fixes, start, stop, health |

### Debian desktop

- **One-tap start and stop**: from the app, a Quick Settings tile, a launcher shortcut or the
  ongoing "Linux running" notification. The desktop opens on the monitor when one is connected,
  otherwise on the phone.
- **GPU acceleration** (experimental switch): apps render on the Adreno 850 through
  [mesa-for-android-container](https://github.com/lfdevs/mesa-for-android-container)
  (OpenGL 4.6, Vulkan 1.4). KWin composites on the GPU too, through a small GLX shim
  (`chroot/glx-tfp-shim/`) that works around Termux:X11's missing DRI3 pixmap export.
- **Hardware video decoding**: H.264, HEVC and VP9 on the phone's video decoder, through V4L2
  and through VA-API with [termux-va](https://github.com/lfdevs/termux-va) (bundled in the app,
  started with the desktop). `mpv` and Firefox are set up to use it by default.
- **Keyboard shortcuts go to Linux**: Alt+Tab, Alt+F4, the Windows key and friends reach KDE
  instead of being taken by Android, HyperOS or HyperDesktop.
- **Shared clipboard** between Android and Linux (Termux:X11).
- Fixes for life in a chroot: DNS over IPv4, a working Chromium sandbox, KDE global shortcuts,
  and no more Plasma crashes from PipeWire's realtime module or Bluetooth activation loops.

### Desktop mode on the monitor

HyperOS only mirrors the phone on an external screen. **Check** and **Prepare** turn it into a
real second screen and keep it that way after every re-root, with a live checklist that
explains each step:

- Zygisk Next and Vector (LSPosed) modules present and enabled, Zygisk injected.
- [HyperDesktop Unlock](https://github.com/the-marox/HyperDesktopUnlock) enabled with the right scope,
  and active in system_server.
- System updates frozen, freeform/resizable window settings, desktop mode on external displays.
- MIUI Home's own monitor desktop switched off (it broke the phone's back and home gestures).
- **Monitor Caption** (`monitor-caption/`, bundled and installed by the app): stock Android title
  bars on the monitor (move, maximize, close, resize with the mouse), no phone status bar on the
  monitor, adjustable window corners, and a fix for a HyperOS display-mode loop that made the
  phone run hot.

All checks run in parallel; a full check takes about 0.6 s. Prepare fixes what it can and only
soft-reboots when a fix needs it (with a countdown you can cancel).

### Monitor card

- Every resolution the monitor supports, read from its EDID and filtered by what the cable can
  carry. HyperOS refuses resolution changes for external screens; the app sets them through the
  DisplayPort driver instead and re-applies your choice after reboots.
- "Use best mode", and a switch to open apps fullscreen.
- **Restore stock / Re-apply** in Settings undoes or restores every monitor patch.

### Linux Terminal VM

Android's Linux Terminal VM crashes on this phone when it is given more than ~3 GB of RAM. The
Terminal card's Prepare applies the fixes, then Start launches the VM and watches it boot:

- `gup_retry`, a small kernel module (`kmod/`) that retries pinning a VM memory page when the
  page is briefly busy, instead of killing the VM.
- Huge pages for the VM's RAM, a free-RAM reserve, the VM memory size, and SELinux rules for the
  VM's sound device.
- VM health on the card and in the notification: RAM locked, huge pages, uptime.

### Phone

- Battery card: level, temperature, watts in/out, charger type, slow-charger warning.
- Optional **80% charge limit** (also for wireless charging), re-applied after every boot.

## How it fits together

```mermaid
flowchart LR
    app["Desktop Modus app"] -- "su (KernelSU)" --> sh["debian-chroot.sh"]
    sh --> chroot["Debian 13 chroot<br/>KDE Plasma (X11)"]
    sh --> x11["Termux:X11 server"]
    sh --> tva["termux-va daemon<br/>(MediaCodec)"]
    chroot --> x11 --> monitor["External monitor"]
    chroot -- "VA-API" --> tva
    app -- "Vector (LSPosed)" --> caption["Monitor Caption<br/>(SystemUI + system_server)"]
    app -- "insmod" --> kmod["gup_retry.ko"]
    app --> vm["Linux Terminal VM"]
```

The app runs every root command through one class (`RootShell`), which refuses anything that
could fully reboot the phone: only soft reboots are allowed, because a full reboot loses the
temporary root this phone runs on.

## Requirements

- **Phone**: Xiaomi 18 Pro Max, HyperOS 4 / Android 17, rooted with KernelSU. The kernel module
  only loads on GKI build `6.18.21-android17-5-g73d8f0bd19e0-ab16191870-4k`; other kernels need a
  rebuild (`kmod/build.sh`).
- **KernelSU modules**: Zygisk Next, Vector (LSPosed), and the HyperDesktop Unlock app.
- **Termux:X11** (the app only; the Termux app is not needed).
- **Debian 13 arm64** root filesystem in `/data/local/debian` (see below).
- Optional: the mesa-for-android-container driver for GPU acceleration.
- Optional: Android's **Linux Terminal** app for the VM.

## Setup

### Build the app

Needs JDK 17 and the Android SDK (API 36).

```sh
cd prepare-desktop-modus
./gradlew :app:assembleDebug     # also builds Monitor Caption and bundles it
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

termux-va is not in this repository. To include it, put its two binaries in
`downloads/termux-va/bin/` first ([how](third_party/termux-va/README.md)); without them the app
still builds and just skips VA-API video decoding.

Grant the app root in the KernelSU manager, open it and tap **Check**.

### Install Debian

1. Download a Debian 13 (trixie) arm64 rootfs, for example from images.linuxcontainers.org, and
   unpack it to `/data/local/debian` on the phone (decompress `.xz` on the PC first; Android's
   `tar` has no xz).
2. Copy `chroot/setup-inside.sh` to `/data/local/debian/root/` and `chroot/debian-chroot.sh` to
   `/data/local/` (the app also installs the latter itself), then run:

   ```sh
   su --mount-master -c 'sh /data/local/debian-chroot.sh run bash /root/setup-inside.sh'
   ```

   It installs KDE Plasma, creates the user `droid`, and applies the chroot fixes. For GPU
   acceleration, also put these in `/data/local/debian/root/` first: the Mesa tarball (renamed
   `mesa-android.tar.gz`), `chroot/gpu-driver-install.sh` and
   `chroot/glx-tfp-shim/libGLX_dmtfp.c`. It then installs the driver, turns the GPU on and builds
   the GLX shim.
3. In the app, tap **Prepare** on the top card, then **Start chroot** on the Debian card.

`debian-chroot.sh` also works on its own: `mount`, `start`, `stop`, `status`, `gpu on|off`,
`tva start|stop|status`, `shell`, `run <cmd>`, `umount`.

## Repository layout

| Folder | What's in it |
|---|---|
| `prepare-desktop-modus/` | The Desktop Modus Android app |
| `monitor-caption/` | Monitor Caption, the Vector (LSPosed) module for the monitor ([README](monitor-caption/README.md)) |
| `chroot/` | `debian-chroot.sh` (start/stop/GPU/video), `setup-inside.sh`, GPU driver install, the GLX shim, GPU and video tests |
| `kmod/` | The `gup_retry` kernel module and its reproducible Docker build (GPL-2.0) |
| `vm/` | Setup and guest config for the Linux Terminal VM |
| `sf-external-modes/` | An experiment that patches SurfaceFlinger for monitor resolutions. **Does not work**; kept for reference ([README](sf-external-modes/README.md)) |
| `terminal-gfxstream-overlay/` | A KernelSU module that turns on gfxstream GPU support in the Linux Terminal app |
| `phone-scripts/` | Early scripts for the Linux Terminal VM |
| `third_party/` | Notices for third-party software bundled in the APK |
| `tools/` | `release.sh`: builds the APK and collects it with termux-va's source for a release |
| `NOTES.md` | The development log: findings, measurements and dead ends |

## Known limits

- termux-va 0.1.0 stalls on H.264 with B-frames and on AV1, so those stay off VA-API: H.264 goes
  through V4L2 instead, AV1 is decoded in software, and Firefox is told not to request AV1.
- Chromium flickers with termux-va; use Firefox for video.
- 4K at 60 Hz needs a 4-lane DisplayPort connection; through a hub that splits USB and video,
  4K runs at 30 Hz.
- Linux has no Bluetooth or IPv6 inside the chroot (Android owns both).

## Licensing

- Everything in this repository is licensed under the **[Apache License 2.0](LICENSE)**, except:
  - **`kmod/`** is **[GPL-2.0-only](kmod/LICENSE)**, as a Linux kernel module must be.
    `kmod/init.py` comes from the Android Open Source Project and keeps its Apache-2.0 license.
  - The Gradle wrapper files (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) are Gradle's,
    under Apache-2.0.
- Source files carry an `SPDX-License-Identifier` line.
- The app's **APK** also contains termux-va, which is **GPL-3.0**. See
  [third_party/termux-va](third_party/termux-va/README.md) for its license, version and source.

## Acknowledgements

This project stands on the work of
[KernelSU](https://github.com/tiann/KernelSU),
Zygisk Next, Vector (LSPosed),
[HyperDesktop Unlock](https://github.com/the-marox/HyperDesktopUnlock),
[Termux:X11](https://github.com/termux/termux-x11),
[mesa-for-android-container](https://github.com/lfdevs/mesa-for-android-container) and
[termux-va](https://github.com/lfdevs/termux-va) by lfdevs,
Debian and KDE.

Not affiliated with or endorsed by Xiaomi. Xiaomi, HyperOS and MIUI are trademarks of Xiaomi.
