# SPDX-License-Identifier: GPL-2.0-only
FROM debian:bookworm-slim
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    make bc bison flex libssl-dev libelf-dev python3 git curl ca-certificates xz-utils cpio kmod \
    file binutils-aarch64-linux-gnu rsync perl zstd libdw-dev zlib1g-dev pkg-config gcc libc6-dev libc6-dev-arm64-cross libgcc-12-dev-arm64-cross && rm -rf /var/lib/apt/lists/*
WORKDIR /work
