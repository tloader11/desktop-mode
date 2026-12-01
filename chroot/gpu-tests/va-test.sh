#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# VA-API through termux-va (github.com/lfdevs/termux-va), run inside the chroot as droid.
# Needs the termux-va daemon running (chroot/termux-va-start.sh) and Termux:X11 on :0.
export LIBVA_DRIVER_NAME=termuxva TERMUX_VA_BRIDGE=1 TERMUX_VA_GPU_BACKEND=kgsl MESA_LOADER_DRIVER_OVERRIDE=kgsl
export TERMUX_VA_X11_DRI3=1 DISPLAY=${DISPLAY:-:0}
export LD_PRELOAD=/usr/lib/aarch64-linux-gnu/libtva_drm_shim_wayland.so
ls -la $LD_PRELOAD /usr/lib/aarch64-linux-gnu/dri/termuxva_drv_video.so
O=/tmp/va-out; mkdir -p $O
echo "== vainfo"; timeout 20 vainfo >$O/vainfo.txt 2>&1; echo "exit=$?"; head -40 $O/vainfo.txt
V=~/Videos/gpu-test
for f in h264.mp4 hevc.mp4 vp9.webm; do
  echo "== ffmpeg vaapi $f"
  ( time timeout 60 ffmpeg -hide_banner -v error -xerror -vaapi_device /dev/kgsl-3d0 -hwaccel vaapi \
      -hwaccel_output_format vaapi -i $V/$f -map 0:v:0 -f null - ) >$O/$f.txt 2>&1; echo "exit=$?"; tail -8 $O/$f.txt
done
