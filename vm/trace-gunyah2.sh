#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Root, on the phone. Finds WHERE the -ENOMEM inside gunyah_demand_page() comes from, by putting
# return probes on every suspected callee and logging only failures. Read-only kernel tracing.
# Usage: sh trace-gunyah2.sh start|dump|stop
T=/sys/kernel/tracing
G=pdm2   # kprobe event group

# name|symbol|fetch-args|filter
PROBES='
gdp|gunyah_demand_page|ret=$retval:s32 gpa=$arg2:x64 write=$arg3:u8|ret != 0 && ret != -2
provide|gunyah_vm_provide_folio|ret=$retval:s32|ret != 0
donate|gunyah_hypercall_memextent_donate|ret=$retval:s64|ret != 0
asmap|gunyah_hypercall_addrspace_map|ret=$retval:s64|ret != 0
predp|gunyah_rm_platform_pre_demand_page|ret=$retval:s32|ret != 0
reclaimdp|gunyah_rm_platform_reclaim_demand_page|ret=$retval:s32|ret != 0
rmerr|gunyah_rm_error_remap|ret=$retval:s32 rm_err=$arg1:s64|ret != 0
hypassign|hyp_assign_table|ret=$retval:s32|ret != 0
scmassign|qcom_scm_assign_mem|ret=$retval:s32|ret != 0
membuf|mem_buf_assign_mem_gunyah|ret=$retval:s32|ret != 0
mtree|mtree_insert_range|ret=$retval:s32|ret != 0
pin|pin_user_pages_fast|ret=$retval:s64|ret != 1
lockedvm|account_locked_vm|ret=$retval:s32|ret != 0
migr|migrate_pages|ret=$retval:s32|ret != 0
chkmig|check_and_migrate_movable_pages_or_folios|ret=$retval:s64|ret != 0
reclaimf|__gunyah_vm_reclaim_folio_locked|ret=$retval:s32|ret != 0
'
# entry probes (every call is logged): count unpins / reclaims of guest memory
ENTRY='
reclaimrange|gunyah_vm_reclaim_range
reclaimfolio|gunyah_vm_reclaim_folio
'
# generic kernel functions: only log when called from the VM's vCPU threads
GENERIC=' mtree pin lockedvm migr chkmig '

case "$1" in
start)
  echo 0 > $T/tracing_on
  echo > $T/trace
  echo 16384 > $T/buffer_size_kb
  echo "$PROBES" | while IFS='|' read -r name sym args filt; do
    [ -z "$name" ] && continue
    echo "-:$G/$name" >> $T/kprobe_events 2>/dev/null
    if ! echo "r:$G/$name $sym $args" >> $T/kprobe_events 2>/dev/null; then
      # entry-arg access ($argN) on a return probe may be unsupported: retry with ret only
      if ! echo "r:$G/$name $sym ret=\$retval:s64" >> $T/kprobe_events 2>/dev/null; then
        echo "SKIP  $name ($sym): $(tail -1 $T/error_log 2>/dev/null)"; continue
      fi
      filt=$(echo "$filt" | sed 's/ && ret != -2//')
    fi
    f="$filt"
    case "$GENERIC" in *" $name "*) f="$filt && comm ~ \"crosvm_vcpu*\"";; esac
    if ! echo "$f" > $T/events/$G/$name/filter 2>/dev/null; then
      echo "$filt" > $T/events/$G/$name/filter 2>/dev/null   # comm filter unsupported
      f="$filt (no comm filter)"
    fi
    echo 1 > $T/events/$G/$name/enable && echo "OK    $name ($sym)  filter: $f"
  done
  echo "$ENTRY" | while IFS='|' read -r name sym; do
    [ -z "$name" ] && continue
    echo "-:$G/$name" >> $T/kprobe_events 2>/dev/null
    if echo "p:$G/$name $sym" >> $T/kprobe_events 2>/dev/null; then
      echo 1 > $T/events/$G/$name/enable && echo "OK    $name ($sym) entry, every call"
    else echo "SKIP  $name ($sym)"; fi
  done
  # stack trace whenever the fatal -ENOMEM comes back from gunyah_demand_page
  echo 'stacktrace if ret == -12' > $T/events/$G/gdp/trigger 2>/dev/null && echo "OK    stacktrace trigger on gdp -12"
  echo 1 > $T/tracing_on
  ;;
dump)
  echo "--- failures per probe"
  grep -oE " (gdp|provide|donate|asmap|predp|reclaimdp|rmerr|hypassign|scmassign|membuf|mtree|pin|lockedvm|migr|chkmig|reclaimf|reclaimrange|reclaimfolio): " $T/trace | sort | uniq -c
  echo "--- around the -12 (40 lines before, 25 after)"
  grep -n "ret=-12" $T/trace | head -3
  L=$(grep -n "gdp:.*ret=-12" $T/trace | head -1 | cut -d: -f1)
  [ -n "$L" ] && sed -n "$((L>40?L-40:1)),$((L+25))p" $T/trace
  ;;
stop)
  echo 0 > $T/tracing_on
  for e in $T/events/$G/*/enable; do echo 0 > "$e"; done 2>/dev/null
  echo '!stacktrace if ret == -12' > $T/events/$G/gdp/trigger 2>/dev/null
  echo "$PROBES$ENTRY" | while IFS='|' read -r name rest; do [ -n "$name" ] && echo "-:$G/$name" >> $T/kprobe_events 2>/dev/null; done
  echo 1408 > $T/buffer_size_kb
  echo 1 > $T/tracing_on
  echo "stopped; remaining $G probes: $(grep -c "$G/" $T/kprobe_events)"
  ;;
esac
