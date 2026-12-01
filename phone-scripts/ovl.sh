# SPDX-License-Identifier: Apache-2.0
set -e
N=/data/adb/terminal_gfx/overlay
APK=/data/adb/modules/terminal_gfxstream/system/product/overlay/TerminalGfxstreamOverlay.apk
nsenter -t 1 -m -- sh -c "
  umount /product/overlay 2>/dev/null && grep -q ' /product/overlay ' /proc/self/mountinfo && echo 'note: removed an earlier bind' || true
" 2>/dev/null || true
rm -rf $N; mkdir -p $N
nsenter -t 1 -m -- cp -a /product/overlay/. $N/
cp $APK $N/TerminalGfxstreamOverlay.apk
REF=$(ls $N/*.apk | head -1)
chown root:root $N/TerminalGfxstreamOverlay.apk; chmod 644 $N/TerminalGfxstreamOverlay.apk
chcon $(ls -Z $REF | cut -d" " -f1) $N/TerminalGfxstreamOverlay.apk
chcon $(ls -Zd /product/overlay | cut -d' ' -f1) $N
ls -lZ $N | head -3; ls -lZ $N/TerminalGfxstreamOverlay.apk; echo "files: $(ls $N | wc -l)"
nsenter -t 1 -m -- mount --bind $N /product/overlay
nsenter -t 1 -m -- ls -lZ /product/overlay/TerminalGfxstreamOverlay.apk
echo "global ns files: $(nsenter -t 1 -m -- ls /product/overlay | wc -l)"
