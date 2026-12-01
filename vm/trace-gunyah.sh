#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Root, on the phone: log every FAILED gunyah_demand_page() (the host-side cause of the
# Linux Terminal VM's "unknown gh exit reason: 3" crash) plus Gunyah memory events.
# Read-only kernel tracing; gone after reboot.  Usage: sh trace-gunyah.sh start|dump|stop
T=/sys/kernel/tracing
case "$1" in
start)
  echo 0 > $T/tracing_on
  echo > $T/trace
  echo 16384 > $T/buffer_size_kb
  echo '-:kprobes/pdm_gdp' >> $T/kprobe_events 2>/dev/null
  if echo 'r:kprobes/pdm_gdp gunyah_demand_page ret=$retval:s32 gpa=$arg2:x64 write=$arg3:u8' >> $T/kprobe_events 2>/dev/null; then
    echo "probe with args"
  elif echo 'r:kprobes/pdm_gdp gunyah_demand_page ret=$retval:s32' >> $T/kprobe_events; then
    echo "probe ret only"
  else
    echo "probe FAILED"; tail -5 $T/error_log; exit 1
  fi
  echo 'ret != 0' > $T/events/kprobes/pdm_gdp/filter
  echo 1 > $T/events/kprobes/pdm_gdp/enable
  echo 1 > $T/events/gunyah/enable
  echo 1 > $T/tracing_on
  grep pdm_gdp $T/kprobe_events
  ;;
dump)
  grep -cE 'pdm_gdp' $T/trace | sed 's/^/failed demand_page events: /'
  grep -E 'pdm_gdp' $T/trace | head -20
  echo '--- gunyah mem events (last 30)'
  grep -E 'gh_rm_mem' $T/trace | tail -30
  ;;
stop)
  echo 0 > $T/events/kprobes/pdm_gdp/enable 2>/dev/null
  echo 0 > $T/events/gunyah/enable
  echo '-:kprobes/pdm_gdp' >> $T/kprobe_events 2>/dev/null
  echo 1408 > $T/buffer_size_kb
  echo stopped
  ;;
esac
