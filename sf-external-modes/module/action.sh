#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
# KernelSU "Action" button: shows whether the patch is in place and in use.
MODDIR=${0%/*}
. "$MODDIR/common.sh"

if is_mounted; then echo "Library: patched copy mounted"; else echo "Library: stock (not mounted)"; fi
if sf_patched; then
  echo "SurfaceFlinger: running the patched library"
else
  echo "SurfaceFlinger: running the stock library (soft reboot needed)"
fi
echo
echo "Last log lines:"
tail -n 8 "$LOG" 2>/dev/null
