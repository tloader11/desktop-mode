# SPDX-License-Identifier: Apache-2.0
N=/data/adb/terminal_gfx/overlay
nsenter -t 1 -m -- umount /product/overlay && echo "bind removed"
nsenter -t 1 -m -- ls /product/overlay | grep -c Gfxstream | sed 's/^/ours visible after umount (expect 0): /'
# original labels per file
nsenter -t 1 -m -- ls -Z /product/overlay > /data/local/tmp/ovl_labels.txt
echo "distinct original labels:"; awk '{print $1}' /data/local/tmp/ovl_labels.txt | sort | uniq -c
DIRL=$(nsenter -t 1 -m -- ls -Zd /product/overlay | cut -d' ' -f1); echo "dir label: $DIRL"
while read -r lab name; do [ -n "$name" ] && chcon "$lab" "$N/$name"; done < /data/local/tmp/ovl_labels.txt
MAJ=$(awk '{print $1}' /data/local/tmp/ovl_labels.txt | sort | uniq -c | sort -rn | head -1 | awk '{print $2}')
chcon "$MAJ" $N/TerminalGfxstreamOverlay.apk; chcon "$DIRL" $N
echo "copies now:"; ls -Z $N | awk '{print $1}' | sort | uniq -c; ls -Zd $N
