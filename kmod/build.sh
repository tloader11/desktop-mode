#!/bin/bash
# SPDX-License-Identifier: GPL-2.0-only
# Reproducible out-of-tree build of gup_retry.ko for GKI
#   6.18.21-android17-5-g73d8f0bd19e0-ab16191870-4k (ci.android.com build 16191870, kernel_aarch64)
#
# Host usage (Git Bash on Windows, or any Linux with Docker), from this directory:
#   ./build.sh            # build image if needed, fetch inputs if needed, build + verify
# Everything heavy lives in the Docker volume "gki-kmod-work" (/work):
#   /work/ci      CI artifacts (.config, Module.symvers, System.map, reference .ko)
#   /work/common  kernel/common @ 73d8f0bd19e0 (shallow)
#   /work/clang   prebuilts/clang/host/linux-x86 @ 663361308e (partial clone, sparse: clang-r584948c)
#   /work/kout    O= build dir after modules_prepare
#   /work/mod     copy of src/ that is actually built
# Output: out/gup_retry.ko (+ out/verify.txt)
set -euo pipefail

IMAGE=gki-kmod-builder:bookworm
VOLUME=gki-kmod-work

if [ ! -f /.dockerenv ]; then
	# Host side. Bind mounts hang on this Docker Desktop, so inputs/outputs go
	# through "docker cp" instead; all heavy state lives in the named volume.
	here=$(cd "$(dirname "$0")" && pwd)
	if true; then	# cached; cheap when Dockerfile is unchanged
		docker build -t "$IMAGE" "$here"
	fi
	docker volume create "$VOLUME" >/dev/null
	export MSYS_NO_PATHCONV=1	# stop Git Bash from mangling container paths
	cid=$(docker create -v "$VOLUME:/work" "$IMAGE" bash /tmp/kmod/build.sh "$@")
	trap 'docker rm -f "$cid" >/dev/null' EXIT
	tar -C "$here/.." -cf - kmod/build.sh kmod/verify.sh kmod/src kmod/tools | docker cp - "$cid:/tmp"
	rc=0; docker start -a "$cid" || rc=$?
	mkdir -p "$here/out"
	hostout=$here/out
	command -v cygpath >/dev/null && hostout=$(cygpath -w "$hostout")	# docker.exe wants C:\...
	docker cp "$cid:/tmp/kmod/out/." "$hostout" || echo "WARNING: copying out/ from container failed" >&2
	exit $rc
fi

# ----------------------------------------------------------------- in container
KM=$(cd "$(dirname "$0")" && pwd)	# /tmp/kmod: build.sh, verify.sh, src/, tools/
KREL=6.18.21-android17-5-g73d8f0bd19e0-ab16191870-4k
KSHA=73d8f0bd19e0c36dd78e50f6a9ed4d42a91b49fe
CLANG_REV=663361308e09e4dc3c3b9c5f97c19f9c61e8a0ac
CLANG_DIR=clang-r584948c
CI=https://ci.android.com/builds/submitted/16191870/kernel_aarch64/latest/raw
JOBS=${JOBS:-4}
KSRC=/work/common
KOUT=/work/kout
MOD=/work/mod

# 1. CI artifacts (GET only; HEAD does not work on ci.android.com)
mkdir -p /work/ci
for f in kernel_aarch64_dot_config kernel_aarch64_Module.symvers vmlinux.symvers System.map zram.ko virtio_balloon.ko; do
	[ -s /work/ci/$f ] || curl -fsSL -o /work/ci/$f "$CI/$f"
done

# 2. kernel source (shallow, single commit)
if [ ! -f $KSRC/Makefile ]; then
	mkdir -p $KSRC && cd $KSRC
	git init -q . && git remote add origin https://android.googlesource.com/kernel/common
	git fetch --depth 1 origin $KSHA
	git -c advice.detachedHead=false checkout -q FETCH_HEAD
fi

# 3. clang-r584948c only (partial clone + sparse checkout, ~0.9 GB download)
if [ ! -x /work/clang/$CLANG_DIR/bin/clang ]; then
	mkdir -p /work/clang && cd /work/clang
	[ -d .git ] || { git init -q . && git remote add origin https://android.googlesource.com/platform/prebuilts/clang/host/linux-x86; }
	git config extensions.partialClone origin
	git config remote.origin.promisor true
	git config remote.origin.partialclonefilter blob:none
	git sparse-checkout set --no-cone /$CLANG_DIR/
	git fetch --depth 1 --filter=blob:none origin $CLANG_REV
	git -c advice.detachedHead=false checkout -q FETCH_HEAD
fi
CLANG_BIN=/work/clang/$CLANG_DIR/bin

# 4. version-probe stubs for rustc/bindgen/pahole so Kconfig keeps the exact CI .config
mkdir -p /work/tools /work/fakerust/sysroot/lib/rustlib/src/rust/library/core/src
touch /work/fakerust/sysroot/lib/rustlib/src/rust/library/core/src/lib.rs
for t in rustc bindgen pahole; do tr -d '\r' < $KM/tools/$t > /work/tools/$t; chmod +x /work/tools/$t; done

export PATH=$CLANG_BIN:$PATH
MK=(make -C $KSRC O=$KOUT ARCH=arm64 LLVM=1 LLVM_IAS=1
    RUSTC=/work/tools/rustc BINDGEN=/work/tools/bindgen PAHOLE=/work/tools/pahole
    KERNELRELEASE=$KREL)

# 5. configure + modules_prepare (only if not done for this exact config)
mkdir -p $KOUT
if ! cmp -s /work/ci/kernel_aarch64_dot_config $KOUT/.config.ci 2>/dev/null || [ ! -f $KOUT/scripts/mod/modpost ]; then
	cp /work/ci/kernel_aarch64_dot_config $KOUT/.config
	"${MK[@]}" olddefconfig
	if ! diff <(grep -v '^#' /work/ci/kernel_aarch64_dot_config | grep -v '^$' | sort) \
	          <(grep -v '^#' $KOUT/.config | grep -v '^$' | sort); then
		echo "ERROR: olddefconfig changed the CI .config (see diff above)" >&2; exit 1
	fi
	# CONFIG_RUST= : skip building rust/ (needs a real rustc; irrelevant for a C module)
	"${MK[@]}" -j$JOBS CONFIG_RUST= modules_prepare
	cp /work/ci/kernel_aarch64_dot_config $KOUT/.config.ci
fi
cp /work/ci/kernel_aarch64_Module.symvers $KOUT/Module.symvers
# CONFIG_MODULE_SIG_PROTECT_LIST: Kleaf generates this list of GKI module names whose
# exports are protected. It only affects symbols *exported* by listed modules, and
# gup_retry exports nothing, so an empty list is equivalent.
: > $KOUT/protected_module_names_list
[ "$(cat $KOUT/include/config/kernel.release)" = "$KREL" ] || { echo "kernel.release mismatch" >&2; exit 1; }

# 6. build the module
rm -rf $MOD && mkdir -p $MOD
for f in $KM/src/*; do tr -d '\r' < "$f" > $MOD/$(basename "$f"); done
"${MK[@]}" -j$JOBS M=$MOD modules

# 7. verify against the stock GKI module and Module.symvers
mkdir -p $KM/out
cp $MOD/gup_retry.ko $KM/out/gup_retry.ko
bash $KM/verify.sh $MOD/gup_retry.ko /work/ci/zram.ko $KOUT/Module.symvers | tee $KM/out/verify.txt
