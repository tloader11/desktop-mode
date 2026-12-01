#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Checks debian-chroot.sh's VA-API launchers (inside the chroot as droid; no X needed).
export PATH=/usr/local/bin:/usr/bin:/bin MESA_LOADER_DRIVER_OVERRIDE=kgsl
V=~/Videos/gpu-test; O=/tmp/va-out; mkdir -p $O
[ -f $V/av1.mkv ] || ffmpeg -v error -i $V/hevc.mp4 -c:v libsvtav1 -preset 10 -an $V/av1.mkv || ffmpeg -v error -i $V/hevc.mp4 -t 3 -c:v libaom-av1 -cpu-used 8 -an $V/av1.mkv
echo "== mpv routing (vo=null)"
for f in h264.mp4 hevc.mp4 vp9.webm av1.mkv; do
  timeout -s KILL 30 mpv --vo=null --no-audio --length=3 -v $V/$f 2>&1 | grep -E "desktop-modus|Using hardware|Using software|hwdec.*fail|Could not" | sort -u | sed "s/^/$f: /"
done
echo "== H.264 through VA-API is off (should fail fast, not hang)"
( time desktop-modus-va timeout -s KILL 30 ffmpeg -v error -vaapi_device /dev/kgsl-3d0 -hwaccel vaapi -hwaccel_output_format vaapi -i $V/h264.mp4 -frames:v 30 -f null - ) 2>&1 | grep -vE "^$|^user|^sys" | tail -3
echo "== AV1 through VA-API is off too (should fail fast)"
( time desktop-modus-va timeout -s KILL 30 ffmpeg -v error -vaapi_device /dev/kgsl-3d0 -hwaccel vaapi -hwaccel_output_format vaapi -i $V/av1.mkv -frames:v 30 -f null - ) 2>&1 | grep -vE "^$|^user|^sys" | tail -3
echo "== HEVC through the helper still uses VA-API"
( time desktop-modus-va timeout -s KILL 30 ffmpeg -v error -xerror -vaapi_device /dev/kgsl-3d0 -hwaccel vaapi -hwaccel_output_format vaapi -i $V/hevc.mp4 -f null - ) 2>&1 | grep -vE "^$|^user|^sys" | tail -3
