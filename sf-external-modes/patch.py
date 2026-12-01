# SPDX-License-Identifier: Apache-2.0
"""Removes Xiaomi's "no resolution change on an external display" checks from HyperOS's
libsurfaceflinger.so (Xiaomi 18 Pro Max, HyperOS 4 / Android 17).

Usage: python -I patch.py stock/libsurfaceflinger.so module/libsurfaceflinger.so

Only patches the exact build below (sha256 checked) and verifies every original
instruction before changing it. See README.md for what each patch does.
"""
import hashlib
import struct
import sys

STOCK_SHA256 = "795d4a96c32007a612fc62956fabd40fb2c279b4ddb83e625c122d633239c8ad"
NOP = 0xD503201F


def b(pc, target):
    """Unconditional branch."""
    return 0x14000000 | (((target - pc) >> 2) & 0x3FFFFFF)


def cbz_w8(pc, target):
    return 0x34000008 | ((((target - pc) >> 2) & 0x7FFFF) << 5)


def bne(pc, target):
    return 0x54000001 | ((((target - pc) >> 2) & 0x7FFFF) << 5)


# (address, original instruction, replacement, what it is)
PATCHES = [
    # SurfaceFlinger::setDesiredDisplayModeSpecs: "Attempt to set desired display modes for
    # external display" -> return INVALID_OPERATION. Skip it: always take the "not external" path.
    (0x52A0C0, cbz_w8(0x52A0C0, 0x52A0D8), b(0x52A0C0, 0x52A0D8), "setDesiredDisplayModeSpecs external check"),
    # Same check in the second (inlined) copy.
    (0x56D7F0, cbz_w8(0x56D7F0, 0x56D808), b(0x56D7F0, 0x56D808), "setDesiredDisplayModeSpecs external check (copy)"),
    # SurfaceFlinger::setDesiredMode: "Attempted to set desired mode for external display" -> give up.
    (0x4FEE34, bne(0x4FEE34, 0x4FEE88), b(0x4FEE34, 0x4FEE88), "setDesiredMode external check"),
] + [
    # Scheduler (7 inlined copies): "Disallowed change external display mode resolution, skip
    # emitModeChangedEvent". Drop the branch so the mode change is always reported.
    (pc, bne(pc, target), NOP, "Scheduler resolution check")
    for pc, target in [
        (0x4C352C, 0x4C353C), (0x4C4E04, 0x4C4E14), (0x4C636C, 0x4C637C), (0x4C81B4, 0x4C81C4),
        (0x4D3C90, 0x4D3CA0), (0x4D5154, 0x4D5164), (0x4D6680, 0x4D6690),
    ]
]


def main(src, dst):
    data = bytearray(open(src, "rb").read())
    digest = hashlib.sha256(data).hexdigest()
    if digest != STOCK_SHA256:
        sys.exit(f"{src}: sha256 {digest} is not the HyperOS build this patch was made for")
    # .text is mapped at file offset == virtual address in this library (LOAD 0x37c000).
    for addr, old, new, what in PATCHES:
        cur = struct.unpack_from("<I", data, addr)[0]
        if cur != old:
            sys.exit(f"{addr:#x} ({what}): found {cur:#010x}, expected {old:#010x}")
        struct.pack_into("<I", data, addr, new)
        print(f"{addr:#x}  {old:08x} -> {new:08x}  {what}")
    open(dst, "wb").write(data)
    print(f"{dst}: sha256 {hashlib.sha256(data).hexdigest()}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
