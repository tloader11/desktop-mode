#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Debug harness for GPU problems in the Debian desktop (Android side, as root, global mount namespace):
#   su --mount-master -c 'sh /data/local/tmp/gpu-debug.sh start [flags]'   restart plasmashell on the GPU with logging
#        flags: extra FD_MESA_DEBUG options, comma-separated (e.g. sysmem,nogrow)
#   ...reproduce the problem...
#   su --mount-master -c 'sh /data/local/tmp/gpu-debug.sh stop'    stop logging, print a summary
# Logs go to /data/local/tmp/gpu-debug/:
#   plasmashell.txt  plasmashell + Mesa debug output and its exit code
#   samples.txt      every 0.2 s: plasmashell RSS, its KGSL (GPU) memory, MemAvailable, GPU reset_count
#   trace.txt        kernel signal trace: who sent SIGKILL (signal 9) to whom
#   dmesg.txt        kernel log while running
#   kgsl-before.txt / kgsl-after.txt   KGSL fault counters
CH=/data/local/debian
D=/data/local/tmp/gpu-debug
# Private trace instance: Android's own trace markers can't overwrite our events there.
T=/sys/kernel/tracing/instances/gpudebug
K=/sys/class/kgsl/kgsl-3d0

kgsl_counters() {
  for f in reset_count pagefaults gpufaults gpufault_procs pagefault_procs; do echo "== $f"; cat $K/$f 2>&1; done
}

# plasmashell's PID inside the chroot (not just any process that mentions the name)
ps_pid() { for q in $(pidof plasmashell); do [ "$(readlink /proc/$q/root)" = "$CH" ] && { echo $q; return; }; done; }

start() {
  rm -rf $D; mkdir -p $D
  kgsl_counters > $D/kgsl-before.txt

  # kernel signal trace, only SIGKILL (generated = who sent it, deliver = who received it)
  mkdir -p $T; echo 0 > $T/tracing_on; echo 8192 > $T/buffer_size_kb; echo > $T/trace
  for e in signal_generate signal_deliver; do
    echo 'sig == 9' > $T/events/signal/$e/filter
    echo 1 > $T/events/signal/$e/enable
  done
  # kernel call stack at the moment a SIGKILL is generated (who in the kernel sent it)
  echo 'stacktrace if sig == 9 && comm != "dbus-daemon"' > $T/events/signal/signal_generate/trigger
  echo 1 > $T/tracing_on

  # kernel log
  setsid dmesg -w < /dev/null > $D/dmesg.txt 2>&1 &
  echo $! > $D/dmesg.pid

  # stop the session's plasmashell, start one on the GPU with Mesa debug output
  p=$(ps_pid); [ -n "$p" ] && kill $p; sleep 2
  echo "$2" > $CH/tmp/gpu-debug-flags
  cat > $CH/tmp/gpu-debug-ps.sh <<'EOF'
k=$(pidof kwin_x11 | cut -d' ' -f1)
eval "export $(tr '\0' '\n' < /proc/$k/environ | grep -E '^(DBUS_SESSION_BUS_ADDRESS|DISPLAY|XDG_RUNTIME_DIR|XDG_CURRENT_DESKTOP|KDE_FULL_SESSION|XDG_SESSION_TYPE|HOME)=' | tr '\n' ' ')"
f=$(cat /tmp/gpu-debug-flags 2>/dev/null)
export MESA_LOADER_DRIVER_OVERRIDE=kgsl MESA_DEBUG=1 LIBGL_DEBUG=verbose MESA_LOG_LEVEL=debug FD_MESA_DEBUG=msgs${f:+,$f}
echo "FD_MESA_DEBUG=$FD_MESA_DEBUG"
unset QT_QUICK_BACKEND
cd ~
plasmashell > /tmp/gpu-debug-ps.txt 2>&1
echo "plasmashell exited with code $? at $(date +%T.%N)" >> /tmp/gpu-debug-ps.txt
EOF
  setsid chroot $CH /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/droid LANG=C.UTF-8     /usr/sbin/runuser -u droid -- /bin/sh /tmp/gpu-debug-ps.sh </dev/null >/dev/null 2>&1 &
  sleep 4
  p=$(ps_pid); echo "plasmashell pid $p (GPU, Mesa debug on, extra flags: ${2:-none})"

  # sampler (detached, so the calling adb/su session can end)
  setsid sh "$0" sampler </dev/null >/dev/null 2>&1 &
  echo "logging to $D; reproduce, then run: sh $0 stop"
}

sampler() {
  ( while [ ! -f $D/stop ]; do
      q=$(ps_pid)
      rss=$( [ -n "$q" ] && awk '/^VmRSS/{print $2}' /proc/$q/status )
      g=/sys/class/kgsl/kgsl/proc/$q
      gpu=$( [ -n "$q" ] && [ -d $g ] && echo "user=$(cat $g/user) kernel=$(cat $g/kernel) mapped=$(cat $g/gpumem_mapped)" )
      echo "$(date +%T.%N | cut -c1-12) pid=${q:-none} rss_kb=${rss:--} $gpu avail_kb=$(awk '/^MemAvailable/{print $2}' /proc/meminfo) resets=$(cat $K/reset_count)"
      sleep 0.2
    done ) > $D/samples.txt 2>&1
}

stop() {
  touch $D/stop; sleep 1
  [ -f $D/dmesg.pid ] && kill $(cat $D/dmesg.pid) 2>/dev/null
  echo 0 > $T/tracing_on
  cat $T/trace > $D/trace.txt
  echo '!stacktrace if sig == 9 && comm != "dbus-daemon"' > $T/events/signal/signal_generate/trigger 2>/dev/null
  rmdir $T 2>/dev/null || { for e in signal_generate signal_deliver; do echo 0 > $T/events/signal/$e/enable; done; }
  kgsl_counters > $D/kgsl-after.txt
  cp $CH/tmp/gpu-debug-ps.txt $D/plasmashell.txt 2>/dev/null
  echo "== SIGKILLs to/from anything but dbus-daemon children:"
  grep -E 'signal_(generate|deliver)' $D/trace.txt | grep -v 'comm=dbus-daemon' | tail -10
  echo "== kernel stack of the first non-dbus SIGKILL:"
  awk '/signal_generate/ && !/comm=dbus-daemon/ {f=1} f && /<stack trace>/ {s=1} s {print} s && /^ *=> / {n++} n>40 {exit}' $D/trace.txt | head -45
  echo "== plasmashell end:"; tail -3 $D/plasmashell.txt
  echo "== last samples:"; tail -6 $D/samples.txt
  echo "== reset_count before/after: $(sed -n 2p $D/kgsl-before.txt) / $(sed -n 2p $D/kgsl-after.txt)"
}

case "$1" in
  start) start "$@" ;;
  stop) stop ;;
  sampler) sampler ;;
  *) sed -n '2,12p' "$0" ;;
esac
