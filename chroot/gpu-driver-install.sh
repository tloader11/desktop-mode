# SPDX-License-Identifier: Apache-2.0
# Installs mesa-for-android-container (GPU driver for the Adreno over KGSL) into the Debian chroot.
# Run inside the chroot as root with the tarball at /tmp/mesa-android.tar.gz (see NOTES.md, GPU acceleration).
# Backs up the Debian files it overwrites once, to /var/backups/mesa-debian-original.tar.gz;
# `debian-chroot.sh gpu-driver-remove` puts them back.
# Runs inside the Debian chroot as root.
set -e
T=/tmp/mesa-android.tar.gz
B=/var/backups/mesa-debian-original.tar.gz
cd /
# files in the tarball that already exist = files we overwrite: back them up once
if [ ! -f "$B" ]; then
  tar tzf "$T" | sed 's#^\./##' | grep -v '/$' | while read -r f; do [ -e "/$f" ] || [ -L "/$f" ] && echo "$f"; done > /tmp/mesa-overwrite.txt || true
  tar czf "$B" -T /tmp/mesa-overwrite.txt
  echo "backed up $(wc -l < /tmp/mesa-overwrite.txt) Debian files to $B"
fi
tar tzf "$T" | sed 's#^\./##' | grep -v '/$' > /var/backups/mesa-android-files.txt
tar xzf "$T" -C /
ldconfig
echo "installed $(wc -l < /var/backups/mesa-android-files.txt) files"
