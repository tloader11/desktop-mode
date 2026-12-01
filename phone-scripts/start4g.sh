# SPDX-License-Identifier: Apache-2.0
P=/data/data/com.android.virtualization.terminal/shared_prefs/terminal_settings.xml
am force-stop com.android.virtualization.terminal
sed 's/name="memory_mib" value="[0-9]*"/name="memory_mib" value="4096"/' $P > /data/local/tmp/ts.xml && cat /data/local/tmp/ts.xml > $P && rm /data/local/tmp/ts.xml
grep memory_mib $P
echo 300 > /proc/sys/vm/watermark_scale_factor; sync; echo 3 > /proc/sys/vm/drop_caches; echo 1 > /proc/sys/vm/compact_memory
echo > /sys/kernel/tracing/trace
am start -n com.android.virtualization.terminal/.LauncherActivity >/dev/null 2>&1; echo "started $(date +%T)"
