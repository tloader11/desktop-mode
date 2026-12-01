#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# termux-va correctness: VA-API decode (downloaded to NV12) vs software decode, plus H.264 variants.
export LIBVA_DRIVER_NAME=termuxva TERMUX_VA_BRIDGE=1 TERMUX_VA_GPU_BACKEND=kgsl MESA_LOADER_DRIVER_OVERRIDE=kgsl
export TERMUX_VA_X11_DRI3=1 DISPLAY=${DISPLAY:-:0}
SHIM=/usr/lib/aarch64-linux-gnu/libtva_drm_shim_wayland.so
V=~/Videos/gpu-test; O=/tmp/va-out; mkdir -p $O
[ -f $V/h264-base.mp4 ] || ffmpeg -v error -i $V/h264.mp4 -c:v libx264 -profile:v baseline -preset fast -an $V/h264-base.mp4
[ -f $V/h264-main-nob.mp4 ] || ffmpeg -v error -i $V/h264.mp4 -c:v libx264 -profile:v main -bf 0 -preset fast -an $V/h264-main-nob.mp4
ffprobe -v error -select_streams v -show_entries stream=profile,has_b_frames,level -of compact $V/h264.mp4
hw() { LD_PRELOAD=$SHIM timeout -s KILL 60 ffmpeg -y -hide_banner -v error -vaapi_device /dev/kgsl-3d0 -hwaccel vaapi -hwaccel_output_format vaapi \
        -i "$1" -vf hwdownload,format=nv12 -f rawvideo -pix_fmt nv12 "$2" 2>&1 | tail -2; }
for f in h264-base.mp4 h264-main-nob.mp4; do
  echo "== $f"
  ffmpeg -y -v error -i $V/$f -f rawvideo -pix_fmt nv12 $O/sw.yuv
  ( time hw $V/$f $O/hw.yuv ) 2>&1 | grep -v '^$\|^user\|^sys'
  python3 - $O/sw.yuv $O/hw.yuv <<'P'
import sys
fs=1920*1080*3//2
a=open(sys.argv[1],'rb').read(); b=open(sys.argv[2],'rb').read()
na,nb=len(a)//fs,len(b)//fs
same=sum(1 for i in range(min(na,nb)) if a[i*fs:(i+1)*fs]==b[i*fs:(i+1)*fs])
print(f"frames sw={na} hw={nb} identical={same}")
P
done
echo "== h264.mp4, TERMUX_VA_PIPELINE_DEPTH=1"
( time TERMUX_VA_PIPELINE_DEPTH=1 hw $V/h264.mp4 $O/hw.yuv ) 2>&1 | grep -v '^$\|^user\|^sys'; echo "hw frames=$(( $(stat -c %s $O/hw.yuv) / (1920*1080*3/2) ))"
rm -f $O/sw.yuv $O/hw.yuv
