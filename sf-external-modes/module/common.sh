# SPDX-License-Identifier: Apache-2.0
# Shared by post-fs-data.sh, action.sh and uninstall.sh.
LIB=/system_ext/lib64/libsurfaceflinger.so
NEW=$MODDIR/libsurfaceflinger.so
STOCK_SHA=795d4a96c32007a612fc62956fabd40fb2c279b4ddb83e625c122d633239c8ad
LOG=$MODDIR/module.log

# Run in init's (global) mount namespace, the one SurfaceFlinger is started in.
global() { /system/bin/nsenter -t 1 -m -- "$@"; }

is_mounted() { global grep -q " $LIB " /proc/self/mountinfo; }

sf_pid() { pidof surfaceflinger | cut -d' ' -f1; }

# True if the running SurfaceFlinger has the patched library loaded (same inode).
sf_patched() {
  pid=$(sf_pid); [ -n "$pid" ] || return 1
  ino=$(stat -c %i "$NEW")
  awk -v i="$ino" '$6 ~ /libsurfaceflinger\.so$/ && $5 == i { f = 1 } END { exit !f }' /proc/$pid/maps
}

log() { echo "$(date '+%F %T') $*" >> "$LOG"; }
