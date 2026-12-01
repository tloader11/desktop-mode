# External display resolution unlock (KernelSU module)

HyperOS's SurfaceFlinger (`/system_ext/lib64/libsurfaceflinger.so`) refuses every resolution
change on an external display. This module bind-mounts a copy with those checks removed.

**Status: tested 2026-11-30, does not work.** With the patch active, Android passes the mode change to SurfaceFlinger,
but Qualcomm's display layer (HWC) refuses it: `setActiveConfig failed ... BAD_CONFIG` and
`ComposerExtn: DisplayExtnImpl::SetActiveConfig: HWC Display 1 is not registered!`. Android
then believes the new mode (2560x1440) while SurfaceFlinger and the monitor stay on the old
one (1920x2160). So Xiaomi's checks hide a limit of the hardware layer. Use the
DisplayPort driver method (edid_modes + hpd, in the app) instead.

## Files

- `stock/libsurfaceflinger.so`: the original library, pulled from the phone, sha256 `795d4a96…c8ad`.
- `patch.py`: makes `module/libsurfaceflinger.so` from it. It refuses any other build and checks
  every original instruction first. Run it with `python -I patch.py stock/libsurfaceflinger.so module/libsurfaceflinger.so`.
- `module/`: the module itself. `build/sf_external_modes.zip` is the zip of it, ready to install.

## The patch (10 instructions)

| Address | Xiaomi check | Change |
|---|---|---|
| 0x52a0c0, 0x56d7f0 | `setDesiredDisplayModeSpecs`: "Attempt to set desired display modes for external display" (returns INVALID_OPERATION) | `cbz` → `b` (always take the not-external path) |
| 0x4fee34 | `setDesiredMode`: "Attempted to set desired mode for external display" | `b.ne` → `b` |
| 0x4c352c, 0x4c4e04, 0x4c636c, 0x4c81b4, 0x4d3c90, 0x4d5154, 0x4d6680 | Scheduler: "Disallowed change external display mode resolution, skip emitModeChangedEvent" (a refresh-rate change passes, a resolution change doesn't) | `b.ne` → `nop` |

## How it loads

KernelSU 3.3.1 doesn't mount a module's `system/` files (it needs a metamodule for that). So
`post-fs-data.sh` does it directly:

1. It checks that the phone's library is still the stock build (by sha256); after a HyperOS
   update it does nothing.
2. It labels the copy `system_lib_file` and bind-mounts it read-only in init's mount namespace.
3. The running SurfaceFlinger keeps the old code. The soft reboot after re-rooting restarts
   SurfaceFlinger, which then loads the patched copy. (Checked: the last soft reboot restarted
   SurfaceFlinger. A zygote restart alone does not.)

A **full reboot always comes back stock**: the bind mount is gone and root is lost.

- **Crash guard:** for 30 minutes after mounting, a background loop watches SurfaceFlinger. If the
  patched one starts 3 times within 90 s, the loop unmounts the copy, disables the module and
  restarts SurfaceFlinger with the stock library. It isn't verified yet whether this loop
  survives `ksud soft-reboot`.
- **Status:** the KernelSU Action button shows whether the copy is mounted and whether
  SurfaceFlinger is running it. The log is `/data/adb/modules/sf_external_modes/module.log`.

## Testing it

1. KSU manager → Modules → Install from storage → `sf_external_modes.zip`, then enable it.
2. Soft reboot. (If the re-root already ran post-fs-data, run
   `su -c 'sh /data/adb/modules/sf_external_modes/post-fs-data.sh'` first.)
3. Press Action: it should say "running the patched library".
4. Plug in the monitor and pick a mode through Android, for example
   `cmd display set-user-preferred-display-mode 2560 1440 60 <displayId>`.
   Before that, clear the driver filter the app may have set:
   `echo '0 0 0 0' > /sys/kernel/debug/drm_dp/edid_modes`, then replug.
