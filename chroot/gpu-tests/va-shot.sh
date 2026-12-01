#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# mpv VA-API playback screenshot (zero-copy vaapi and vaapi-copy), inside the chroot as droid.
export LIBVA_DRIVER_NAME=termuxva TERMUX_VA_BRIDGE=1 TERMUX_VA_GPU_BACKEND=kgsl MESA_LOADER_DRIVER_OVERRIDE=kgsl
export TERMUX_VA_X11_DRI3=1 DISPLAY=${DISPLAY:-:0}
SHIM=/usr/lib/aarch64-linux-gnu/libtva_drm_shim_wayland.so
V=~/Videos/gpu-test; O=/tmp/va-out; mkdir -p $O
for hw in vaapi vaapi-copy; do
  LD_PRELOAD=$SHIM timeout -s KILL 30 mpv --no-config --no-audio --fs --length=8 --hwdec=$hw --vo=gpu --gpu-api=opengl $V/hevc.mp4 >/dev/null 2>&1 &
  sleep 4; timeout -s KILL 10 spectacle -b -n -f -o $O/shot-$hw.png >/dev/null 2>&1; echo "spectacle $hw exit=$?"
  wait
done
