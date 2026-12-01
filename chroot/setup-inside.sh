#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Runs INSIDE the Debian chroot as root (via: debian-chroot.sh run bash /root/setup-inside.sh)
set -e
export DEBIAN_FRONTEND=noninteractive

echo "== no service starts inside the chroot (no init system)"
printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d; chmod 755 /usr/sbin/policy-rc.d

echo "== Android network groups (kernel/netd may require these for sockets)"
getent group aid_inet    >/dev/null || groupadd -g 3003 aid_inet
getent group aid_net_raw >/dev/null || groupadd -g 3004 aid_net_raw
usermod -a -G aid_inet,aid_net_raw root
id _apt >/dev/null 2>&1 && usermod -g aid_inet _apt

echo "== hostname"
echo debian-chroot > /etc/hostname
grep -q debian-chroot /etc/hosts || printf '127.0.0.1 localhost\n::1 localhost\n127.0.1.1 debian-chroot\n' > /etc/hosts

echo "== apt base"
apt-get update
apt-get install -y sudo locales dbus dbus-x11 ca-certificates curl nano less bash-completion
sed -i 's/^# *\(en_US.UTF-8\)/\1/' /etc/locale.gen && locale-gen >/dev/null
update-locale LANG=en_US.UTF-8

echo "== user droid (uid 1000), passwordless sudo"
if ! id droid >/dev/null 2>&1; then
  if getent passwd 1000 >/dev/null; then echo "uid 1000 taken by $(getent passwd 1000 | cut -d: -f1)"; exit 1; fi
  useradd -m -u 1000 -s /bin/bash -G sudo,audio,video,aid_inet,aid_net_raw droid
fi
echo 'droid ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/droid; chmod 440 /etc/sudoers.d/droid
passwd -d droid >/dev/null   # no password; the screen locker is disabled below

echo "== KDE Plasma (X11 session), without a display manager"
apt-get install -y kde-plasma-desktop kwin-x11 plasma-workspace konsole dolphin \
  fonts-noto-core fonts-noto-color-emoji mesa-utils pipewire-audio
# (sddm/Xorg may get pulled in, but never start: policy-rc.d and no init system.)

echo "== Browser sandbox"
# Chromium refuses to start without a sandbox ("No usable sandbox!"). Its namespace sandbox can't
# work here (a process in a chroot may not create user namespaces), but the setuid helper can:
# the chroot's own mount is not nosuid (only /data itself is). Firefox needs nothing extra.
apt-get install -y chromium-sandbox 2>/dev/null || true

echo "== Plasma tweaks for the chroot"
sudo -u droid mkdir -p /home/droid/.config
sudo -u droid tee /home/droid/.config/kscreenlockerrc >/dev/null <<'X'
[Daemon]
Autolock=false
LockOnResume=false
X
# PipeWire's realtime module (loaded by Plasma's media features) sets RLIMIT_RTTIME to 0 without
# RealtimeKit, and the kernel then SIGKILLs plasmashell. Don't load it for our user.
sudo -u droid mkdir -p /home/droid/.config/pipewire/client.conf.d
sudo -u droid tee /home/droid/.config/pipewire/client.conf.d/90-desktop-modus-no-rt.conf >/dev/null <<'X'
context.properties = {
    module.rt = false
}
X
# KDE's Bluetooth module (bluedevil) keeps activating obexd, which fails without BlueZ in the
# chroot (about once a second, wasting CPU). There is no Bluetooth here: don't load it.
sudo -u droid tee -a /home/droid/.config/kded6rc >/dev/null <<'X'

[Module-bluedevil]
autoload=false
X
echo "== GPU driver (optional): mesa-for-android-container for the Adreno GPU"
# Put downloads/mesa-for-android-container/*.tar.gz as /root/mesa-android.tar.gz and
# chroot/gpu-driver-install.sh as /root/gpu-driver-install.sh before running this script.
GPU_TGZ=/root/mesa-android.tar.gz
GPU_SHA256=79e1aaf5a49e204fae68a5c87c76248701ba723f4349bda87d310f456c5705cf  # 27.0.0-devel-20261025-r2, debian_trixie_arm64
if [ -f "$GPU_TGZ" ] && [ -f /root/gpu-driver-install.sh ]; then
  if echo "$GPU_SHA256  $GPU_TGZ" | sha256sum -c --quiet; then
    cp "$GPU_TGZ" /tmp/mesa-android.tar.gz
    sh /root/gpu-driver-install.sh
    mkdir -p /etc/desktop-modus && : > /etc/desktop-modus/gpu   # GPU switch on (app: Debian card)
    echo "GPU driver installed, GPU acceleration on"
  else
    echo "GPU driver skipped: checksum of $GPU_TGZ does not match (a different release?)"
  fi
else
  echo "GPU driver skipped: $GPU_TGZ / gpu-driver-install.sh not found (see NOTES.md, GPU acceleration)"
fi

echo "== KWin on the GPU (optional): the dmtfp GLX shim"
# Put chroot/glx-tfp-shim/libGLX_dmtfp.c as /root/libGLX_dmtfp.c before running this script.
# Mesa's GPU drivers can't bind Termux:X11 pixmaps as textures, so KWin's GPU compositing shows
# black windows; this GLX vendor shim copies the changed window parts instead. debian-chroot.sh's
# kwin_x11 wrapper loads it when GPU acceleration is on.
if [ -f /root/libGLX_dmtfp.c ] && [ -f /etc/desktop-modus/gpu ]; then
  apt-get install -y build-essential libx11-dev libxext-dev libxdamage-dev libxfixes-dev libgl-dev libglvnd-dev
  mkdir -p /usr/local/lib/aarch64-linux-gnu
  gcc -O2 -Wall -shared -fPIC -o /usr/local/lib/aarch64-linux-gnu/libGLX_dmtfp.so.0 /root/libGLX_dmtfp.c \
      -lX11 -lXext -lXdamage -lXfixes -lGL -ldl && ldconfig && echo "dmtfp shim installed: KWin composites on the GPU"
else
  echo "dmtfp shim skipped: /root/libGLX_dmtfp.c not found or GPU acceleration off"
fi

apt-get clean
echo "== SETUP DONE"
