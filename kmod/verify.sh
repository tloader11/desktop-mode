#!/bin/bash
# SPDX-License-Identifier: GPL-2.0-only
# verify.sh <our.ko> <reference stock .ko> <Module.symvers>
# Compares vermagic, struct module size, and modversion CRCs; checks imports vs Module.symvers.
set -uo pipefail
KO=$1 REF=$2 SYMVERS=$3
NM=${NM:-llvm-nm}; READELF=${READELF:-llvm-readelf}
rc=0

echo "== vermagic"
v1=$(modinfo -F vermagic "$KO"); v2=$(modinfo -F vermagic "$REF")
echo "ours: $v1"; echo "ref : $v2"
[ "$v1" = "$v2" ] && echo "vermagic: IDENTICAL" || { echo "vermagic: MISMATCH"; rc=1; }

echo "== .gnu.linkonce.this_module (struct module) size"
s1=$($READELF -S -W "$KO" | awk '$2==".gnu.linkonce.this_module"{print $6}')
s2=$($READELF -S -W "$REF" | awk '$2==".gnu.linkonce.this_module"{print $6}')
echo "ours: $s1  ref: $s2"; [ "$s1" = "$s2" ] && echo "struct module size: IDENTICAL" || { echo "struct module size: MISMATCH"; rc=1; }

dump() { # print "crc name" from __versions and extended modversions sections
python3 -I - "$1" <<'EOF'
import sys, struct
data = open(sys.argv[1], 'rb').read()
shoff, = struct.unpack_from('<Q', data, 0x28)
shentsize, shnum, shstrndx = struct.unpack_from('<HHH', data, 0x3a)
secs = []
for i in range(shnum):
    name, typ, flags, addr, off, size = struct.unpack_from('<IIQQQQ', data, shoff + i * shentsize)
    secs.append((name, off, size))
stroff = secs[shstrndx][1]
def nm(n): return data[stroff + n:data.index(b'\0', stroff + n)].decode()
s = {nm(n): data[o:o + z] for n, o, z in secs}
out = {}
v = s.get('__versions', b'')
for i in range(0, len(v), 64):
    crc, = struct.unpack_from('<Q', v, i)
    out[v[i + 8:i + 64].split(b'\0')[0].decode()] = crc & 0xffffffff
crcs, names = s.get('__version_ext_crcs', b''), s.get('__version_ext_names', b'').split(b'\0')
for i in range(len(crcs) // 4):
    out[names[i].decode()] = struct.unpack_from('<I', crcs, 4 * i)[0]
for k in sorted(out): print('0x%08x %s' % (out[k], k))
EOF
}

echo "== imported symbols vs Module.symvers"
$NM -u "$KO" | awk '{print $NF}' | sort -u | while read -r sym; do
	line=$(awk -v s="$sym" '$2==s{print $1, $3, $4}' "$SYMVERS")
	if [ -n "$line" ]; then printf '  %-32s OK   %s\n' "$sym" "$line"; else printf '  %-32s MISSING from Module.symvers\n' "$sym"; fi
done | tee /tmp/imports.txt
grep -q MISSING /tmp/imports.txt && rc=1

echo "== modversion CRCs: ours vs Module.symvers vs reference module"
dump "$KO" > /tmp/ours.crc; dump "$REF" > /tmp/ref.crc
while read -r crc sym; do
	sv=$(awk -v s="$sym" '$2==s{print $1}' "$SYMVERS")
	rf=$(awk -v s="$sym" '$2==s{print $1}' /tmp/ref.crc)
	st=OK
	[ "$crc" = "$sv" ] || { st=SYMVERS-MISMATCH; rc=1; }
	if [ -n "$rf" ]; then [ "$crc" = "$rf" ] && st="$st, ==ref" || { st="$st, REF-MISMATCH($rf)"; rc=1; }; fi
	printf '  %-32s %s  %s\n' "$sym" "$crc" "$st"
done < /tmp/ours.crc

echo "== modinfo"
modinfo "$KO" | grep -v '^filename'
[ $rc = 0 ] && echo "VERIFY: PASS" || echo "VERIFY: FAIL"
exit $rc
