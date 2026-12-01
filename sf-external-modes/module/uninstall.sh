#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Removing the module: drop the bind mount. SurfaceFlinger keeps the patched code until it
# restarts (soft reboot); a full reboot always comes back stock.
MODDIR=${0%/*}
. "$MODDIR/common.sh"
is_mounted && global umount -l "$LIB"
