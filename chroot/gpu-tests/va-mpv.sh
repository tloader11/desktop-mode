#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# termux-va: H.264 B-frame isolation + mpv VA-API playback (inside the chroot as droid, X on :0).
export LIBVA_DRIVER_NAME=termuxva TERMUX_VA_BRIDGE=1 TERMUX_VA_GPU_BACKEND=kgsl MESA_LOADER_DRIVER_OVERRIDE=kgsl
export TERMUX_VA_X11_DRI3=1 DISPLAY=${DISPLAY:-:0}
SHIM=/usr/lib/aarch64-linux-gnu/libtva_drm_shim_wayland.so
V=~/Videos/gpu-test; O=/tmp/va-out; mkdir -p $O
[ -f $V/h264-high-nob.mp4 ] || ffmpeg -v error -i $V/h264.mp4 -c:v libx264 -profile:v high -bf 0 -preset fast -an $V/h264-high-nob.mp4
[ -f $V/h264-main-b.mp4 ] || ffmpeg -v error -i $V/h264.mp4 -c:v libx264 -profile:v main -bf 3 -preset fast -an $V/h264-main-b.mp4
for f in h264-high-nob.mp4 h264-main-b.mp4; do
  LD_PRELOAD=$SHIM timeout -s KILL 40 ffmpeg -y -v error -vaapi_device /dev/kgsl-3d0 -hwaccel vaapi -hwaccel_output_format vaapi \
     -i $V/$f -vf hwdownload,format=nv12 -f rawvideo -pix_fmt nv12 $O/hw.yuv >/dev/null 2>&1
  echo "$f: hw frames=$(( $(stat -c %s $O/hw.yuv 2>/dev/null || echo 0) / 3110400 ))/300"
done
rm -f $O/hw.yuv
for hw in vaapi vaapi-copy; do
  for f in hevc.mp4 vp9.webm; do
    LD_PRELOAD=$SHIM timeout -s KILL 30 mpv --no-config --no-audio --fs --length=8 --hwdec=$hw --vo=gpu --gpu-api=opengl \
       --msg-level=all=warn,vd=v,cplayer=info,vo/gpu=v --term-status-msg='frame-drops=${frame-drop-count} decoder-drops=${decoder-frame-drop-count}' \
       $V/$f >$O/mpv-$hw-$f.log 2>&1 & P=$!
    sleep 4; C1=$(awk '{print $14+$15}' /proc/$P/stat 2>/dev/null)
    wait $P; echo "mpv $hw $f exit=$?"
    grep -iE "Using hardware|hwdec|VO:|error|fail|frame-drops" $O/mpv-$hw-$f.log | grep -v "^ *$" | sort -u | head -8
  done
done
