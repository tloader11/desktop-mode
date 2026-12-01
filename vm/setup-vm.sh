#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Runs inside the Android Linux Terminal VM (Debian), as root:
#   sudo sh <path-to>/setup-vm.sh
# 1. Detaches the virtio sound device: on HyperOS its host side (crosvm_vu_snd) is blocked
#    by SELinux, and the first time the guest opens an audio stream the whole VM crashes.
# 2. Repairs package installs interrupted by such a crash.
# 3. Sets up sshd on port 8022 (key-only) for user droid, using android_vm.pub next to this script.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
log() { printf '\n== %s\n' "$*"; }

if [ "${1:-}" != "--no-sound" ]; then
  log "1/5 Keeping sound (pass --no-sound to detach it if the VM keeps crashing)"
  rm -f /etc/modprobe.d/no-virtio-snd.conf
  systemctl disable no-virtio-snd.service 2>/dev/null
else
log "1/5 Detaching virtio sound device"
for d in /sys/bus/virtio/drivers/virtio_snd/virtio*; do
  [ -e "$d" ] && echo "${d##*/}" > /sys/bus/virtio/drivers/virtio_snd/unbind && echo "detached ${d##*/}"
done
echo 'blacklist virtio_snd' > /etc/modprobe.d/no-virtio-snd.conf
cat > /etc/systemd/system/no-virtio-snd.service <<'EOF'
[Unit]
Description=Detach virtio sound device (its host side crashes the VM on HyperOS)
DefaultDependencies=no
After=systemd-modules-load.service
Before=sound.target sysinit.target

[Service]
Type=oneshot
ExecStart=/bin/sh -c 'for d in /sys/bus/virtio/drivers/virtio_snd/virtio*; do [ -e "$$d" ] && echo "$${d##*/}" > /sys/bus/virtio/drivers/virtio_snd/unbind; done; true'

[Install]
WantedBy=sysinit.target
EOF
systemctl daemon-reload
systemctl enable no-virtio-snd.service
fi

log "2/5 Repairing interrupted package installs"
dpkg --configure -a

log "3/5 Installing OpenSSH server"
apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y openssh-server

log "4/5 sshd on port 8022, key-only login for droid"
mkdir -p /etc/ssh/sshd_config.d
printf 'Port 8022\nPasswordAuthentication no\n' > /etc/ssh/sshd_config.d/10-android-vm.conf
install -d -m 700 -o droid -g droid /home/droid/.ssh
KEY="$HERE/android_vm.pub"
if [ -f "$KEY" ]; then
  touch /home/droid/.ssh/authorized_keys
  grep -qF "$(cat "$KEY")" /home/droid/.ssh/authorized_keys || cat "$KEY" >> /home/droid/.ssh/authorized_keys
  chown droid:droid /home/droid/.ssh/authorized_keys
  chmod 600 /home/droid/.ssh/authorized_keys
  echo "key installed"
else
  echo "KEY NOT FOUND at $KEY"
fi
systemctl enable ssh
systemctl restart ssh

log "5/5 Check"
ss -tln | grep -q ':8022 ' && echo "OK  sshd listening on 8022" || echo "FAIL sshd not listening on 8022"
su droid -c 'sudo -n true' 2>/dev/null && echo "OK  droid has passwordless sudo" || echo "FAIL droid needs a password for sudo"
echo READY
