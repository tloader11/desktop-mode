# SPDX-License-Identifier: Apache-2.0
T=$(ls -t /data/tombstones/tombstone_* 2>/dev/null | grep -v '\.pb' | head -1); echo "tombstone: $T"
[ -n "$T" ] && grep -E "^(Cmdline|pid|signal|Abort message)|^    #0[0-9]" "$T" | head -20
echo "=== crosvm log lines before crash"
logcat -d -v time -t 6000 | grep -E "crosvm|gfxstream|AdrenoVK|vulkan" | grep -iE "error|fail|abort|fatal|unsupported|missing|extension|VK_|feature|Check failed|FATAL" | grep -vE "adbd|DigestGenerator|MiEvent|MiSight" | tail -15
