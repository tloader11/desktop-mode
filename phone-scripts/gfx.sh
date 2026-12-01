# SPDX-License-Identifier: Apache-2.0
P=/data/data/com.android.virtualization.terminal/shared_prefs/terminal_settings.xml
am force-stop com.android.virtualization.terminal; sleep 2
cp -p $P /data/local/tmp/terminal_settings.bak
if ! grep -q gfxstream_enabled $P; then
  grep -v '</map>' $P > /data/local/tmp/ts.xml; echo '    <boolean name="gfxstream_enabled" value="true" />' >> /data/local/tmp/ts.xml; echo '</map>' >> /data/local/tmp/ts.xml
else
  sed 's/name="gfxstream_enabled" value="[a-z]*"/name="gfxstream_enabled" value="true"/' $P > /data/local/tmp/ts.xml
fi
cat /data/local/tmp/ts.xml > $P; rm /data/local/tmp/ts.xml; cat $P
echo 300 > /proc/sys/vm/watermark_scale_factor; sync; echo 3 > /proc/sys/vm/drop_caches; echo 1 > /proc/sys/vm/compact_memory; sleep 2
am start -n com.android.virtualization.terminal/.LauncherActivity >/dev/null 2>&1
for i in $(seq 1 25); do p=$(pidof crosvm_debian); [ -n "$p" ] && break; sleep 1; done; echo crosvm=$p
sleep 20; kill -0 $p 2>/dev/null && echo "VM up $(grep VmLck /proc/$p/status | tr -s ' ')" || echo VM-DIED
logcat -d -v time | grep "virtualizationmanager::crosvm: Running crosvm with args" | tail -1 | sed 's/", "/\n/g' | grep -E "gpu|vhost-user|snd|gfx|wayland|context"
logcat -d -v time -t 3000 | grep -iE "gfxstream|gpu.*(fail|error|support)|vulkan" | grep -vE "adbd|avc:" | tail -8
