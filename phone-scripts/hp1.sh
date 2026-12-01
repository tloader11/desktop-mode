# SPDX-License-Identifier: Apache-2.0
C=/data/data/com.android.virtualization.terminal/files/linux/vm_config.json
[ -f $C.nohp ] || cp -p $C $C.nohp
sed 's/"hugepages": false/"hugepages": true/' $C.nohp > /data/local/tmp/c.json && cat /data/local/tmp/c.json > $C && rm /data/local/tmp/c.json
grep hugepages $C
echo advise > /sys/kernel/mm/transparent_hugepage/shmem_enabled
echo madvise > /sys/kernel/mm/transparent_hugepage/defrag
cat /sys/kernel/mm/transparent_hugepage/shmem_enabled /sys/kernel/mm/transparent_hugepage/defrag
sync; echo 3 > /proc/sys/vm/drop_caches; echo 1 > /proc/sys/vm/compact_memory
cat /proc/buddyinfo | grep Normal
