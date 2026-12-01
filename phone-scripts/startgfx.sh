# SPDX-License-Identifier: Apache-2.0
P=/data/data/com.android.virtualization.terminal/shared_prefs/terminal_settings.xml
am force-stop com.android.virtualization.terminal; sleep 2; cat $P
echo 300 > /proc/sys/vm/watermark_scale_factor; sync; echo 3 > /proc/sys/vm/drop_caches; echo 1 > /proc/sys/vm/compact_memory; sleep 2
am start -n com.android.virtualization.terminal/.LauncherActivity >/dev/null 2>&1
for i in $(seq 1 25); do p=$(pidof crosvm_debian); [ -n "$p" ] && break; sleep 1; done; echo crosvm=$p
sleep 20; kill -0 $p 2>/dev/null && echo "VM up $(grep VmLck /proc/$p/status | tr -s ' ')" || echo VM-DIED
logcat -d -v time | grep "virtualizationmanager::crosvm: Running crosvm with args" | tail -1 | sed 's/", "/\n/g' | grep -E "gpu|gfx|context|vulkan|egl|wayland"
logcat -d -v time -t 4000 | grep -iE "gfxstream|rutabaga|vulkan|kgsl|crosvm.*(gpu|error)" | grep -vE "adbd|HWUI|flutter|AdrenoVK-0\(.*Driver Path" | tail -12
