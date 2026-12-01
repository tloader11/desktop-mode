#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Root, on the phone: forwards localhost ports to the Linux Terminal VM, looking up the VM's
# address on every connection (the avf_tap_fixed subnet changes across soft reboots).
#   127.0.0.1:8022 -> VM sshd (22)
#   127.0.0.1:3389 -> VM KRdp RDP server (3389)
if [ "$1" = "--connect" ]; then
  ip=$(ip -4 neigh show dev avf_tap_fixed 2>/dev/null | awk '{print $1; exit}')
  if [ -z "$ip" ]; then
    host=$(ip -4 addr show avf_tap_fixed | awk '/inet /{split($2,a,"/"); print a[1]; exit}')
    ip="${host%.*}.118"
  fi
  exec toybox nc "$ip" "${2:-22}"
fi
start_relay() { # $1 = local port, $2 = VM port
  for p in $(pgrep -f "toybox nc -L -s 127.0.0.1 -p $1 "); do kill "$p"; done
  setsid nohup toybox nc -L -s 127.0.0.1 -p "$1" sh /data/local/tmp/vmrelay.sh --connect "$2" >/dev/null 2>&1 </dev/null &
}
start_relay 8022 22
start_relay 3389 3389
echo "relays (re)started: 8022->22, 3389->3389"
