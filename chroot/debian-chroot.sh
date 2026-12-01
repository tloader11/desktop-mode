#!/system/bin/sh
# Debian 13 chroot + KDE Plasma (X11) on Termux:X11, for a temp-rooted phone (KernelSU).
# Run as root in the global mount namespace:  su --mount-master -c 'sh /data/local/debian-chroot.sh <cmd>'
#   mount         mount /proc /sys /dev ... into the chroot (idempotent), refresh DNS
#   x11           start the Termux:X11 server (:0) and open its window on the external display
#   plasma        start KDE Plasma (X11) as user droid on :0
#   start         mount + x11 + plasma (or just reopen the viewer if already running)
#   stop          stop everything in the chroot + the X server (mounts stay)
#   status        one line: mounted / X server / Plasma / GPU
#   gpu on|off    use the Adreno GPU for the desktop (needs mesa-for-android-container; applies at next start)
#   gpu status    on / off / unavailable
#   gpu-driver-remove  put Debian's own Mesa back (from the backup made at install) and turn GPU off
#   tva start|stop|status  termux-va, the MediaCodec daemon behind VA-API video decoding (starts with
#                 Plasma when the GPU is on and /data/local/termux-va exists)
#   umount        stop + unmount everything
#   shell [user]  interactive shell in the chroot (default root)
#   run <cmd...>  run a command as root in the chroot
# SPDX-License-Identifier: Apache-2.0
CH=/data/local/debian
USER_NAME=droid
# Android display id for the viewer: the external monitor if connected, else the phone screen (0)
ext_display() { dumpsys display 2>/dev/null | grep -o 'DisplayViewport{type=EXTERNAL[^}]*displayId=[0-9]*' | grep -o '[0-9]*$' | head -1; }
# toybox mount lacks --make-private/--make-slave; KernelSU ships a full busybox
BB=/data/adb/ksu/bin/busybox
mount()  { "$BB" mount "$@"; }
umount() { "$BB" umount "$@"; }

is_mounted() { grep -q " $1 " /proc/mounts; }

do_mount() {
  # /data is nosuid,nodev: self-bind the chroot so sudo (setuid) and device nodes work.
  # Android's mounts are "shared": make ours private/slave FIRST, or mounts leak into Android's tree.
  if ! is_mounted "$CH"; then
    mount --bind "$CH" "$CH" && mount --make-private "$CH" && mount -o remount,bind,suid,dev,exec "$CH" || return 1
  fi
  is_mounted "$CH/proc"    || mount -t proc proc "$CH/proc"
  is_mounted "$CH/sys"     || mount -t sysfs sysfs "$CH/sys"
  # /dev: one-way (slave) copy, so nothing mounted below it propagates back into Android's /dev
  is_mounted "$CH/dev"     || { mount --bind /dev "$CH/dev" && mount --make-slave "$CH/dev"; }
  is_mounted "$CH/dev/pts" || { mount --bind /dev/pts "$CH/dev/pts" && mount --make-slave "$CH/dev/pts"; }
  [ -d "$CH/dev/shm" ] || mkdir -m 1777 "$CH/dev/shm"
  is_mounted "$CH/dev/shm" || mount -t tmpfs -o mode=1777,size=1G tmpfs "$CH/dev/shm"
  is_mounted "$CH/tmp"     || mount -t tmpfs -o mode=1777 tmpfs "$CH/tmp"
  is_mounted "$CH/run"     || mount -t tmpfs -o mode=755 tmpfs "$CH/run"
  mkdir -p "$CH/mnt/sdcard"
  is_mounted "$CH/mnt/sdcard" || { mount --bind /storage/emulated/0 "$CH/mnt/sdcard" && mount --make-slave "$CH/mnt/sdcard"; }
  mkdir -p "$CH/run/user/1000" "$CH/run/dbus" && chown 1000:1000 "$CH/run/user/1000" && chmod 700 "$CH/run/user/1000"
  write_dns
  # Time zone: follow Android's
  tz=$(getprop persist.sys.timezone)
  if [ -n "$tz" ] && [ -e "$CH/usr/share/zoneinfo/$tz" ]; then
    ln -sf "/usr/share/zoneinfo/$tz" "$CH/etc/localtime"; echo "$tz" > "$CH/etc/timezone"
  fi
  echo "mounted; DNS: $(grep '^nameserver' "$CH/etc/resolv.conf" | cut -d' ' -f2 | tr '\n' ' '); TZ: $tz"
}

in_chroot() { chroot "$CH" /usr/bin/env -i HOME=/root TERM=${TERM:-xterm-256color} PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin LANG=C.UTF-8 "$@"; }

show_viewer() {
  d=${DISPLAY_ID:-$(ext_display)}; d=${d:-0}
  write_dns
  remove_key_interceptor
  kbd=true; [ "$d" != 0 ] && kbd=false
  set_x11_prefs showAdditionalKbd=$kbd enableAccessibilityServiceAutomatically=false
  am start --display "$d" --windowingMode 1 -n com.termux.x11/.MainActivity >/dev/null 2>&1
  echo "viewer opened on display $d"
}

# DNS for the chroot. Only IPv4 servers: IPv6 does not work from the chroot (its sockets are not
# routed by Android's netd), and Wi-Fi networks often hand out IPv6-only DNS servers, which then
# leaves Debian without name resolution. The active network's IPv4 servers first, then public ones.
# Also makes glibc prefer IPv4 addresses, so programs don't first try IPv6 and wait for a timeout.
# Runs at mount and each time the viewer opens, so it follows network changes.
write_dns() {
  [ -d "$CH/etc" ] || return 0
  v4=$(dumpsys connectivity 2>/dev/null | sed -n 's/.*DnsAddresses: \[\([^]]*\)\].*/\1/p' | grep -m1 '[0-9]' \
    | tr ', /' '\n\n\n' | grep -E '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$')
  list=$(printf '%s\n' $v4 1.1.1.1 8.8.8.8 | awk 'NF && !seen[$0]++' | head -3)
  rm -f "$CH/etc/resolv.conf"
  { echo "# written by debian-chroot.sh (Android's IPv4 DNS + public fallbacks)"
    for s in $list; do echo "nameserver $s"; done
    echo "options timeout:2 attempts:2"; } > "$CH/etc/resolv.conf"
  grep -qs '^precedence ::ffff:0:0/96 100' "$CH/etc/gai.conf" \
    || echo 'precedence ::ffff:0:0/96 100  # debian-chroot.sh: prefer IPv4 (no IPv6 route in the chroot)' >> "$CH/etc/gai.conf"
}

# Termux:X11 settings, written into its preferences file:
# - showAdditionalKbd: the extra-keys bar (ESC / CTRL / arrows), off on a monitor (there is a real
#   keyboard), on for the phone.
# - enableAccessibilityServiceAutomatically: Termux:X11 turns its KeyInterceptor back on itself.
# Changing a setting while the viewer runs (CHANGE_PREFERENCE broadcast) makes Termux:X11 recreate
# its window, after which it stops drawing the X cursor. So only when a value is wrong: close the
# viewer app (the X server is a separate root process and keeps running), write the file, and let
# am start open it fresh. Arguments: name=true|false ...
X11_PREFS=/data/data/com.termux.x11/shared_prefs/com.termux.x11_preferences.xml
set_x11_prefs() {
  [ -f "$X11_PREFS" ] || return 0
  todo=
  for kv in "$@"; do
    k=${kv%%=*}; v=${kv#*=}
    now=$(grep -o "name=\"$k\" value=\"[a-z]*\"" "$X11_PREFS" | grep -o '"[a-z]*"$' | tr -d '"')
    [ "$now" = "$v" ] || todo="$todo $kv"
  done
  [ -z "$todo" ] && return 0
  am force-stop com.termux.x11
  tmp=$CH/tmp/.x11prefs.$$
  cp "$X11_PREFS" "$tmp"
  for kv in $todo; do
    k=${kv%%=*}; v=${kv#*=}
    if grep -q "name=\"$k\"" "$tmp"; then
      sed "s|name=\"$k\" value=\"[a-z]*\"|name=\"$k\" value=\"$v\"|" "$tmp" > "$tmp.n" && mv "$tmp.n" "$tmp"
    else
      grep -v '^</map>' "$tmp" > "$tmp.n"; echo "    <boolean name=\"$k\" value=\"$v\" />" >> "$tmp.n"; echo '</map>' >> "$tmp.n"
      mv "$tmp.n" "$tmp"
    fi
  done
  # cat > keeps the file's owner, mode and SELinux label
  grep -q '</map>' "$tmp" && cat "$tmp" > "$X11_PREFS"
  rm -f "$tmp" "$tmp.n"
  echo "Termux:X11 settings:$todo"
}

# Keyboard shortcuts (Alt+Tab, Meta/Win) reach the X session through the Monitor Caption module:
# it makes Android 17's KeyGestureController treat the Termux:X11 window as one that captures the
# keyboard. Termux:X11's own KeyInterceptor accessibility service is not used: on this phone its
# answers came too late (Android passes a key on after 500 ms) and it delayed keys everywhere.
# Removes it if an older version of this script enabled it; other services are kept.
KEY_INTERCEPTOR=com.termux.x11/com.termux.x11.utils.KeyInterceptor
remove_key_interceptor() {
  cur=$(settings get secure enabled_accessibility_services); [ "$cur" = null ] && cur=
  case ":$cur:" in
    *":$KEY_INTERCEPTOR:"*)
      rest=$(echo "$cur" | tr ':' '\n' | grep -vx "$KEY_INTERCEPTOR" | grep . | tr '\n' ':' | sed 's/:$//')
      if [ -n "$rest" ]; then settings put secure enabled_accessibility_services "$rest"
      else settings delete secure enabled_accessibility_services >/dev/null; fi
      echo "Termux:X11 key interceptor removed (the Monitor Caption module forwards shortcuts)" ;;
  esac
}

# When started from an app's su, children inherit the app's cgroup and OOM score: Android would
# kill the desktop together with the app. Move into the root cgroups and out of the OOM killer's way.
detach_from_caller() {
  for f in /sys/fs/cgroup/cgroup.procs /dev/cpuset/cgroup.procs /dev/blkio/cgroup.procs /dev/cpuctl/system/cgroup.procs; do
    [ -e "$f" ] && echo $$ > "$f" 2>/dev/null
  done
  echo -900 > /proc/$$/oom_score_adj 2>/dev/null
}

do_x11() {
  pgrep -f com.termux.x11.CmdEntryPoint >/dev/null && { echo "X server already running"; show_viewer; return; }
  apk=$(pm path com.termux.x11 | head -1 | cut -d: -f2)
  [ -z "$apk" ] && { echo "Termux:X11 not installed"; return 1; }
  rm -rf "$CH/tmp/.X11-unix" "$CH/tmp/.X0-lock"
  # The server creates its socket in $TMPDIR/.X11-unix -> the chroot's /tmp
  CLASSPATH="$apk" TMPDIR="$CH/tmp" setsid nohup /system/bin/app_process / com.termux.x11.CmdEntryPoint :0 -ac \
    >"$CH/tmp/termux-x11.log" 2>&1 </dev/null &
  i=0; while [ $i -lt 20 ] && [ ! -S "$CH/tmp/.X11-unix/X0" ]; do sleep 0.5; i=$((i+1)); done
  chmod 1777 "$CH/tmp/.X11-unix" 2>/dev/null; chmod 777 "$CH/tmp/.X11-unix/X0" 2>/dev/null
  show_viewer
  [ -S "$CH/tmp/.X11-unix/X0" ] && echo "X server up on :0" || { echo "X server failed:"; tail -5 "$CH/tmp/termux-x11.log"; return 1; }
}

# GPU acceleration: mesa-for-android-container (Turnip/Freedreno over KGSL) in the chroot.
# Installed files are listed in GPU_FILES; Debian's overwritten originals are in GPU_BACKUP.
GPU_FLAG=$CH/etc/desktop-modus/gpu
GPU_FILES=$CH/var/backups/mesa-android-files.txt
GPU_BACKUP=$CH/var/backups/mesa-debian-original.tar.gz
gpu_state() {
  [ -f "$GPU_FILES" ] || { echo unavailable; return; }
  [ -f "$GPU_FLAG" ] && echo on || echo off
}
do_gpu() {
  case "$1" in
    on)  [ -f "$GPU_FILES" ] || { echo "GPU driver not installed"; return 2; }
         mkdir -p "$(dirname "$GPU_FLAG")" && touch "$GPU_FLAG" ;;
    off) rm -f "$GPU_FLAG" ;;
  esac
  echo "gpu=$(gpu_state)"
}
do_gpu_driver_remove() {
  [ -f "$GPU_FILES" ] || { echo "GPU driver not installed"; return 0; }
  rm -f "$GPU_FLAG"
  # delete the driver's files, then restore Debian's originals
  ( cd "$CH" && while read -r f; do rm -f "$f"; done < "$GPU_FILES" )
  [ -f "$GPU_BACKUP" ] && "$BB" tar xzf "$GPU_BACKUP" -C "$CH"
  chroot "$CH" /sbin/ldconfig
  rm -f "$GPU_FILES"
  echo "Debian Mesa restored; gpu=$(gpu_state)"
}
# Extra environment for the desktop session when the GPU is on. The flag file may hold its own
# VAR=value words (one line) to tune it; empty = the default below.
# KWin on the GPU (2026-12-01): Mesa's GPU drivers do texture-from-pixmap through DRI3
#  BuffersFromPixmap, which Termux:X11 refuses (BadPixmap), so KWin's GPU compositing showed every
#  window black. The dmtfp GLX shim (chroot/glx-tfp-shim, installed by setup-inside.sh as
#  /usr/local/lib/aarch64-linux-gnu/libGLX_dmtfp.so.0) copies just the changed parts of each
#  window instead; the kwin_x11 wrapper below loads it. Without the shim, or with
#  DESKTOP_MODUS_KWIN_SOFTWARE=1 in the flag file, KWin composites on llvmpipe as before.
# (plasmashell dying after drag selections was PipeWire's module-rt setting RLIMIT_RTTIME to 0,
#  not the GPU; fixed with ~droid/.config/pipewire/client.conf.d/90-desktop-modus-no-rt.conf.)
GPU_DEFAULT_ENV="MESA_LOADER_DRIVER_OVERRIDE=kgsl"

# /usr/local/bin/kwin_x11 comes before /usr/bin in the session PATH, and plasma_session starts the
# window manager by that name.
install_kwin_wrapper() {
  w=$CH/usr/local/bin/kwin_x11
  cat > $w.new <<'WRAP'
#!/bin/sh
# Desktop Modus: KWin with GPU acceleration on (MESA_LOADER_DRIVER_OVERRIDE set).
# Mesa's GPU drivers can't bind Termux:X11 pixmaps as textures (DRI3 BuffersFromPixmap is
# refused), which left every window black. The dmtfp GLX shim copies the changed parts instead,
# so KWin composites on the GPU; it updates a texture when KWin re-binds it, so KWin must re-bind
# on every change (strict binding). Without the shim, or with DESKTOP_MODUS_KWIN_SOFTWARE=1,
# KWin composites in software (llvmpipe) while Plasma and the apps keep the GPU.
SHIM=/usr/local/lib/aarch64-linux-gnu/libGLX_dmtfp.so.0
if [ -n "$MESA_LOADER_DRIVER_OVERRIDE" ]; then
  if [ "$DESKTOP_MODUS_KWIN_SOFTWARE" != 1 ] && [ -e "$SHIM" ]; then
    export __GLX_VENDOR_LIBRARY_NAME=dmtfp
    kwriteconfig6 --file kwinrc --group Compositing --key GLStrictBinding true
    kwriteconfig6 --file kwinrc --group Compositing --key GLStrictBindingFollowsDriver false
  else
    export LIBGL_ALWAYS_SOFTWARE=1
    unset MESA_LOADER_DRIVER_OVERRIDE
  fi
fi
exec /usr/bin/kwin_x11 "$@"
WRAP
  chmod 755 $w.new
  cmp -s $w.new $w 2>/dev/null && rm -f $w.new || mv -f $w.new $w
}
# KDE's global shortcut daemon (kglobalacceld) is normally started by systemd; in the chroot the
# session bus had no service file for it, so KWin and Plasma started before it couldn't register
# their shortcuts and kglobalshortcutsrc stored them as "none" (Alt+Tab and ~200 others dead).
# The service file lets the first call start it. The one-time repair drops the "none" entries
# whose default is a real key, so they come back as defaults (backup next to the file).
install_kglobalaccel_service() {
  svc=$CH/usr/share/dbus-1/services/org.kde.kglobalaccel.service
  bin=$(ls "$CH"/usr/lib/*/libexec/kglobalacceld 2>/dev/null | head -1); bin=${bin#"$CH"}
  if [ -n "$bin" ] && [ ! -f "$svc" ]; then
    printf '[D-BUS Service]\nName=org.kde.kglobalaccel\nExec=%s\n' "$bin" > "$svc"
    echo "KDE shortcut daemon service file installed"
  fi
  f=$CH/home/$USER_NAME/.config/kglobalshortcutsrc
  mark=$CH/home/$USER_NAME/.config/.desktop-modus-shortcuts-repaired
  if [ -f "$f" ] && [ ! -e "$mark" ]; then
    cp -p "$f" "$f.desktop-modus-backup"
    awk '!/^\[/ && (i = index($0, "=none,")) { d = substr($0, i + 6); sub(/,.*/, "", d); if (d != "none" && d != "") next } { print }' \
      "$f.desktop-modus-backup" > "$f.new" && cat "$f.new" > "$f"
    rm -f "$f.new"
    echo "KDE shortcuts repaired: $(grep -c '=none,' "$f.desktop-modus-backup") disabled before, $(grep -c '=none,' "$f") now"
    : > "$mark"; chown "$(stat -c %u:%g "$f")" "$mark"
  fi
}
# Hardware video decoding through VA-API (2026-12-01). Mesa's termuxva VA driver (part of
#  mesa-for-android-container) sends the compressed video to termux-va (github.com/lfdevs/termux-va),
#  a daemon on the Android side that decodes it with MediaCodec. The app installs the daemon to
#  TVA_DIR; it listens in the chroot's /tmp/termux-va/, the driver's default path. termux-va 0.1.0
#  stalls on H.264 with B-frames and on AV1 ("failed to send format descriptor", upstream issue #4),
#  so those stay off VA-API: mpv decodes H.264 through V4L2 (/dev/video32, the same hardware) and
#  AV1 in software; Firefox decodes H.264 in software and asks sites for VP9 instead of AV1.
TVA_DIR=/data/local/termux-va
TVA_SOCK_DIR=$CH/tmp/termux-va
TVA_DRIVER=$CH/usr/lib/aarch64-linux-gnu/dri/termuxva_drv_video.so
tva_state() {
  { [ -x "$TVA_DIR/termux-va" ] && [ -e "$TVA_DRIVER" ]; } || { echo unavailable; return; }
  [ "$(gpu_state)" = on ] || { echo off; return; }
  pgrep -f "^$TVA_DIR/termux-va" >/dev/null && echo running || echo stopped
}
tva_start() {
  case "$(tva_state)" in unavailable|off) tva_stop; return 0 ;; running) [ -S "$TVA_SOCK_DIR/termux-va.sock" ] && return 0 ;; esac
  is_mounted "$CH/tmp" || return 0
  tva_stop
  mkdir -p "$TVA_SOCK_DIR" && chmod 1777 "$TVA_SOCK_DIR"
  # umask 0: the socket must be usable by droid (uid 1000). Only the daemon goes to the background
  # (an "a && b &" list would leave a shell waiting on it, holding the caller's output open).
  ( cd "$TVA_DIR" || exit 1; umask 0
    TERMUX_VA_SOCKET_DIR="$TVA_SOCK_DIR" setsid nohup "$TVA_DIR/termux-va" >>"$TVA_SOCK_DIR/termux-va.log" 2>&1 </dev/null & )
  i=0; while [ $i -lt 10 ] && [ ! -S "$TVA_SOCK_DIR/termux-va.sock" ]; do sleep 0.5; i=$((i+1)); done
  if [ -S "$TVA_SOCK_DIR/termux-va.sock" ]; then echo "termux-va running: hardware video decoding (VA-API)"
  else echo "termux-va did not start; log: $TVA_SOCK_DIR/termux-va.log"; fi
}
tva_stop() {
  pkill -f "^$TVA_DIR/termux-va" 2>/dev/null || return 0
  i=0; while [ $i -lt 10 ] && pgrep -f "^$TVA_DIR/termux-va" >/dev/null; do sleep 0.5; i=$((i+1)); done
  pkill -9 -f "^$TVA_DIR/termux-va" 2>/dev/null; return 0
}

# Writes stdin to file $1 (mode $2) only if the content changed.
put_file() {
  cat > "$1.new" && chmod "$2" "$1.new"
  cmp -s "$1.new" "$1" 2>/dev/null && rm -f "$1.new" || mv -f "$1.new" "$1"
}
VA_MARK="Desktop Modus: VA-API"
VA_FILES="usr/local/bin/desktop-modus-va usr/local/bin/mpv usr/local/share/desktop-modus/mpv-hwdec.lua \
usr/local/bin/firefox-esr usr/lib/firefox-esr/defaults/pref/desktop-modus-va.js \
home/$USER_NAME/.local/share/applications/firefox-esr.desktop"
# The launchers exist only while VA-API can work (GPU on, driver and daemon installed); otherwise
# they are removed again (only files carrying VA_MARK, never the user's own).
install_video_accel() {
  case "$(tva_state)" in
    unavailable|off)
      for f in $VA_FILES; do grep -qs "$VA_MARK" "$CH/$f" && rm -f "$CH/$f"; done
      return 0 ;;
  esac
  mkdir -p "$CH/usr/local/share/desktop-modus"
  put_file "$CH/usr/local/bin/desktop-modus-va" 755 <<'X'
#!/bin/sh
# Desktop Modus: VA-API - runs a program with hardware video decoding through termux-va
# (Mesa's termuxva driver -> the termux-va daemon on Android -> MediaCodec). Settings from
# github.com/lfdevs/termux-va doc/user-guide.md (Snapdragon, Termux:X11). Without the daemon's
# socket the program just runs normally. H.264 and AV1 are left out (termux-va 0.1.0 stalls on
# H.264 B-frames and on AV1) unless TERMUX_VA_DISABLE_H264=0 / TERMUX_VA_DISABLE_AV1=0 is set.
if [ -S /tmp/termux-va/termux-va.sock ]; then
  export LIBVA_DRIVER_NAME=termuxva TERMUX_VA_BRIDGE=1 TERMUX_VA_GPU_BACKEND=kgsl TERMUX_VA_X11_DRI3=1
  export TERMUX_VA_DISABLE_H264="${TERMUX_VA_DISABLE_H264-1}" TERMUX_VA_DISABLE_AV1="${TERMUX_VA_DISABLE_AV1-1}"
  [ "$TERMUX_VA_DISABLE_H264" = 0 ] && unset TERMUX_VA_DISABLE_H264
  [ "$TERMUX_VA_DISABLE_AV1" = 0 ] && unset TERMUX_VA_DISABLE_AV1
  export MESA_LOADER_DRIVER_OVERRIDE="${MESA_LOADER_DRIVER_OVERRIDE:-kgsl}"
  export LD_PRELOAD="/usr/lib/aarch64-linux-gnu/libtva_drm_shim_wayland.so${LD_PRELOAD:+:$LD_PRELOAD}"
fi
exec "$@"
X
  put_file "$CH/usr/local/bin/mpv" 755 <<'X'
#!/bin/sh
# Desktop Modus: VA-API - mpv with hardware video decoding: mpv-hwdec.lua picks the decoder per
# file (VA-API for HEVC/VP9, V4L2 for H.264, software for AV1) unless hwdec is set on the command line or in
# mpv.conf. OpenGL output: mpv's Vulkan output hangs on Termux:X11.
exec /usr/local/bin/desktop-modus-va /usr/bin/mpv --vo=gpu --gpu-api=opengl \
  --scripts-append=/usr/local/share/desktop-modus/mpv-hwdec.lua "$@"
X
  put_file "$CH/usr/local/share/desktop-modus/mpv-hwdec.lua" 644 <<'X'
-- Desktop Modus: VA-API - picks mpv's hardware decoder per file, unless hwdec was set by the user.
-- HEVC/VP9: VA-API through termux-va (decoded frames go to the GPU without a copy).
-- H.264, or no termux-va: V4L2 (/dev/video32, same hardware; termux-va stalls on H.264 B-frames).
-- AV1: software (termux-va 0.1.0 stalls on AV1, and FFmpeg has no V4L2 AV1 decoder).
local utils = require "mp.utils"
if mp.get_property("options/hwdec", "no") ~= "no" then return end
local hw = { h264 = true, hevc = true, vp9 = true }
mp.add_hook("on_preloaded", 50, function()
  local codec
  for _, t in ipairs(mp.get_property_native("track-list") or {}) do
    if t.type == "video" and not t.image and (t.selected or not codec) then codec = t.codec end
  end
  if not codec or not hw[codec] then return end
  local va = utils.file_info("/tmp/termux-va/termux-va.sock") ~= nil
  local dec = (codec ~= "h264" and va) and "vaapi" or "v4l2m2m-copy"
  mp.msg.verbose("desktop-modus: " .. codec .. " -> hwdec=" .. dec)
  mp.set_property("file-local-options/hwdec", dec)
end)
X
  put_file "$CH/usr/local/bin/firefox-esr" 755 <<'X'
#!/bin/sh
# Desktop Modus: VA-API - Firefox ESR with hardware video decoding (prefs in
# /usr/lib/firefox-esr/defaults/pref/desktop-modus-va.js).
export MOZ_DRM_DEVICE=/dev/kgsl-3d0
exec /usr/local/bin/desktop-modus-va /usr/lib/firefox-esr/firefox-esr "$@"
X
  if [ -d "$CH/usr/lib/firefox-esr/defaults/pref" ]; then
    put_file "$CH/usr/lib/firefox-esr/defaults/pref/desktop-modus-va.js" 644 <<'X'
// Desktop Modus: VA-API - Firefox hardware video decoding through termux-va (defaults; about:config
// still wins). From github.com/lfdevs/termux-va doc/user-guide.md.
pref("media.hardware-video-decoding.force-enabled", true);
pref("gfx.webrender.all", true);
pref("widget.dmabuf.force-enabled", true);
pref("layers.acceleration.force-enabled", true);
// termux-va 0.1.0 stalls on AV1: without AV1, sites like YouTube send VP9, which decodes in hardware.
pref("media.av1.enabled", false);
X
  fi
  # Menu entry: the system one runs /usr/lib/firefox-esr/firefox-esr directly; this copy runs the
  # launcher above (a user entry with the same name replaces the system one).
  sys=$CH/usr/share/applications/firefox-esr.desktop
  if [ -f "$sys" ]; then
    h=$CH/home/$USER_NAME
    for d in .local .local/share .local/share/applications; do
      [ -d "$h/$d" ] || { mkdir "$h/$d" && chown 1000:1000 "$h/$d"; }
    done
    { echo "# $VA_MARK launcher (debian-chroot.sh)"
      sed 's#^Exec=/usr/lib/firefox-esr/firefox-esr#Exec=/usr/local/bin/firefox-esr#' "$sys"
    } | put_file "$h/.local/share/applications/firefox-esr.desktop" 644
    chown 1000:1000 "$h/.local/share/applications/firefox-esr.desktop"
  fi
}

gpu_env() {
  [ "$(gpu_state)" = on ] || return 0
  e=$(head -n1 "$GPU_FLAG" 2>/dev/null)
  echo "${e:-$GPU_DEFAULT_ENV}"
}

# True if a plasmashell runs inside the chroot (pgrep -f alone also matches any command line
# that merely mentions the word, e.g. a status check).
plasma_running() {
  for q in $(pidof plasmashell); do [ "$(readlink /proc/$q/root)" = "$CH" ] && return 0; done
  return 1
}

do_plasma() {
  plasma_running && { echo "Plasma already running"; return; }
  install_kwin_wrapper
  install_kglobalaccel_service
  tva_start
  install_video_accel
  setsid chroot "$CH" /usr/bin/env -i HOME=/home/$USER_NAME USER=$USER_NAME LOGNAME=$USER_NAME SHELL=/bin/bash \
    PATH=/usr/local/bin:/usr/bin:/bin LANG=C.UTF-8 DISPLAY=:0 XDG_RUNTIME_DIR=/run/user/1000 \
    XDG_SESSION_TYPE=x11 XDG_CURRENT_DESKTOP=KDE KDE_FULL_SESSION=true $(gpu_env) \
    /usr/sbin/runuser -u $USER_NAME -- /bin/sh -c 'cd ~; exec dbus-run-session -- startplasma-x11 >/tmp/plasma.log 2>&1' \
    </dev/null >/dev/null 2>&1 &
  echo "Plasma starting, GPU $(gpu_state) (log: $CH/tmp/plasma.log)"
}

# PIDs of every process whose root is the chroot (one ls instead of a readlink per process)
chroot_pids() { ls -l /proc/[0-9]*/root 2>/dev/null | grep -- "-> $CH\$" | sed 's#.*/proc/\([0-9]*\)/root.*#\1#'; }

do_stop() {
  # Everything running inside the chroot (Plasma, its helpers, D-Bus, open chroot shells), then the X server
  pids=$(chroot_pids); [ -n "$pids" ] && kill $pids 2>/dev/null
  i=0; while [ $i -lt 10 ] && [ -n "$(chroot_pids)" ]; do sleep 0.5; i=$((i+1)); done
  pids=$(chroot_pids); [ -n "$pids" ] && kill -9 $pids 2>/dev/null
  am force-stop com.termux.x11
  pkill -f com.termux.x11.CmdEntryPoint
  tva_stop
  echo "stopped"
}

do_status() {
  m=no; is_mounted "$CH" && m=yes
  x=stopped; pgrep -f com.termux.x11.CmdEntryPoint >/dev/null && x=running
  p=stopped; plasma_running && p=running
  echo "mounted=$m xserver=$x plasma=$p gpu=$(gpu_state) tva=$(tva_state)"
}

do_umount() {
  do_stop
  for m in mnt/sdcard run tmp dev/shm dev/pts dev sys proc; do is_mounted "$CH/$m" && umount -l "$CH/$m"; done
  is_mounted "$CH" && umount -l "$CH"
  echo "unmounted"
}

case "$1" in
  mount)  do_mount ;;
  x11)    detach_from_caller; do_x11 ;;
  plasma) detach_from_caller; do_plasma ;;
  start)  [ -x "$CH/usr/bin/startplasma-x11" ] || { echo "Debian chroot not installed at $CH"; exit 2; }
          detach_from_caller; do_mount && do_x11 && do_plasma ;;
  stop)   do_stop ;;
  status) do_status ;;
  dns)    write_dns; cat "$CH/etc/resolv.conf" ;;
  umount) do_umount ;;
  shell)  do_mount >/dev/null; u=${2:-root}; chroot "$CH" /usr/bin/env -i TERM=${TERM:-xterm-256color} LANG=C.UTF-8 PATH=/usr/bin:/bin:/usr/sbin:/sbin /usr/sbin/runuser -l "$u" ;;
  run)    shift; do_mount >/dev/null; in_chroot "$@" ;;
  gpu)    do_gpu "$2" ;;
  gpu-driver-remove) do_gpu_driver_remove ;;
  tva)    case "$2" in
            start)  do_mount >/dev/null && tva_start && install_video_accel ;;
            stop)   tva_stop; echo "tva=$(tva_state)" ;;
            *)      echo "tva=$(tva_state)" ;;
          esac ;;
  *)      sed -n '2,17p' "$0" ;;
esac
