#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Bind-mounts the patched libsurfaceflinger.so over the stock one. KernelSU 3.3.1 doesn't
# mount module system/ files by itself (no metamodule), so this does it directly. The running
# SurfaceFlinger keeps the old library; the next soft reboot starts it with the patched one.
MODDIR=${0%/*}
. "$MODDIR/common.sh"

if is_mounted; then
  log "already mounted"
  exit 0
fi

sha=$(sha256sum "$LIB" | cut -d' ' -f1)
if [ "$sha" != "$STOCK_SHA" ]; then
  log "NOT mounted: $LIB is a different build ($sha). HyperOS was updated; rebuild the patch."
  exit 0
fi

chown 0:0 "$NEW"
chmod 644 "$NEW"
chcon u:object_r:system_lib_file:s0 "$NEW"
if ! global mount --bind "$NEW" "$LIB"; then
  log "mount FAILED"
  exit 0
fi
# Read-only is nice to have (the copy lives in root-only /data/adb anyway); toybox refuses it.
global mount -o remount,bind,ro "$LIB" 2>/dev/null || true
log "mounted; takes effect when SurfaceFlinger restarts (soft reboot)"

# Crash guard: if the patched SurfaceFlinger keeps dying (3 starts within 90 s), put the
# stock library back, disable the module and restart SurfaceFlinger once more.
[ -f "$MODDIR/guard.pid" ] && kill -0 "$(cat "$MODDIR/guard.pid")" 2>/dev/null && exit 0
(
  seen=""; times=""; end=$(( $(date +%s) + 1800 ))
  while [ "$(date +%s)" -lt "$end" ]; do
    pid=$(sf_pid)
    if [ -n "$pid" ] && sf_patched && ! echo " $seen " | grep -q " $pid "; then
      seen="$seen $pid"; now=$(date +%s); times="$times $now"
      recent=0; for t in $times; do [ $((now - t)) -le 90 ] && recent=$((recent + 1)); done
      log "patched SurfaceFlinger running (pid $pid, $recent start(s) in 90 s)"
      if [ "$recent" -ge 3 ]; then
        log "CRASH LOOP: restoring the stock library and disabling the module"
        global umount -l "$LIB"
        touch "$MODDIR/disable"
        setprop ctl.restart surfaceflinger
        break
      fi
    fi
    sleep 2
  done
  rm -f "$MODDIR/guard.pid"
) </dev/null >/dev/null 2>&1 &
echo $! > "$MODDIR/guard.pid"
