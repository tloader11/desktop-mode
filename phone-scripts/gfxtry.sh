# SPDX-License-Identifier: Apache-2.0
# usage: sh gfxtry.sh "<renderer_features>"   (empty string = no features)
FEAT="$1"
D=/data/data/com.android.virtualization.terminal
C=$D/files/linux/vm_config.json; P=$D/shared_prefs/terminal_settings.xml
am force-stop com.android.virtualization.terminal; sleep 2
[ -f $C.bak ] || cp -p $C $C.bak
sed 's/name="gfxstream_enabled" value="[a-z]*"/name="gfxstream_enabled" value="false"/' $P > /data/local/tmp/p.xml && cat /data/local/tmp/p.xml > $P
GPU="\"gpu\": {\"backend\": \"gfxstream\", \"context_types\": [\"gfxstream-vulkan\", \"gfxstream-composer\"], \"renderer_features\": \"$FEAT\", \"renderer_use_vulkan\": true, \"renderer_use_surfaceless\": true}"
sed -e "s|\"gpu\": {[^}]*}|$GPU|" -e 's|"params": "\([^"]*\)"|"params": "\1 gfxstream_enabled"|' -e 's|gfxstream_enabled gfxstream_enabled|gfxstream_enabled|' $C.bak > /data/local/tmp/c.json && cat /data/local/tmp/c.json > $C
grep -E '"gpu"|"params"' $C
TS=$(ls /data/tombstones | wc -l)
echo 300 > /proc/sys/vm/watermark_scale_factor; sync; echo 3 > /proc/sys/vm/drop_caches; echo 1 > /proc/sys/vm/compact_memory; sleep 2
am start -n com.android.virtualization.terminal/.LauncherActivity >/dev/null 2>&1
for i in $(seq 1 25); do p=$(pidof crosvm_debian); [ -n "$p" ] && break; sleep 1; done
sleep 20; kill -0 $p 2>/dev/null && echo "RESULT: VM UP $(grep VmLck /proc/$p/status | tr -s ' ')" || echo "RESULT: VM DIED"
logcat -d -v time | grep "virtualizationmanager::crosvm: Running crosvm with args" | tail -1 | sed 's/", "/\n/g' | grep -E "^--gpu"
[ "$(ls /data/tombstones | wc -l)" != "$TS" ] || true
logcat -d -v time -t 3000 | grep -E "Abort message|GFXSTREAM.*(ERROR|error|Failed|fail)|gh exit reason" | grep -v adbd | tail -4
