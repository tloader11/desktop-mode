# SPDX-License-Identifier: Apache-2.0
D=/data/data/com.android.virtualization.terminal; C=$D/files/linux/vm_config.json; P=$D/shared_prefs/terminal_settings.xml
am force-stop com.android.virtualization.terminal; sleep 2
[ -f $C.bak ] && cat $C.bak > $C && rm $C.bak
sed 's/name="gfxstream_enabled" value="[a-z]*"/name="gfxstream_enabled" value="false"/' $P > /data/local/tmp/p.xml && cat /data/local/tmp/p.xml > $P
grep -E '"gpu"|"params"' $C; grep -E "gfxstream|memory" $P
echo 300 > /proc/sys/vm/watermark_scale_factor; sync; echo 3 > /proc/sys/vm/drop_caches; echo 1 > /proc/sys/vm/compact_memory; sleep 2
am start -n com.android.virtualization.terminal/.LauncherActivity >/dev/null 2>&1
for i in $(seq 1 25); do p=$(pidof crosvm_debian); [ -n "$p" ] && break; sleep 1; done
sleep 20; kill -0 $p 2>/dev/null && echo "VM UP $(grep VmLck /proc/$p/status | tr -s ' ')" || echo "VM DIED"
logcat -d -v time | grep "virtualizationmanager::crosvm: Running crosvm with args" | tail -1 | sed 's/", "/\n/g' | grep -E "^--gpu"
