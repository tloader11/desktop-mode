# Monitor Caption (LSPosed / Vector module)

Stock Android title bars for app windows on an external monitor, on HyperOS 4
(Xiaomi 18 Pro Max). The bar has back, minimize, maximize/restore and close buttons,
and you can drag and resize windows with the mouse. Windows on the phone and the rear
screen keep Xiaomi's floating-window controls.

## Why

HyperOS's window shell always uses Xiaomi's caption (`MulWinSwitchDecorViewModel`).
Those captions can't be used on a monitor: Xiaomi's freeform gesture listeners
(`[Gesture Monitor] miui-gesture`) only exist on display 0 (the phone) and display 1
(the rear screen). HyperOS also shrinks its floating windows (a "freeform scale" of
0.7), so on a monitor they are tiny.

Turning on Android's own desktop mode instead
(`persist.wm.debug.desktop_mode_enforce_device_restrictions=false`) does not help.
HyperOS still swaps in its own caption, and desktop mode puts SystemUI's
`DesktopWallpaperActivity` on the monitor. SystemUI then takes on the monitor's
configuration (149 dpi), which shrinks the phone's status bar. That test is logged in
`phone-state/CHANGES.md`, which is kept on the developer's PC only (`phone-state/` is not
in git, because device snapshots may contain private settings).

## How

`WMShellModule.provideWindowDecorViewModel` (in `/system_ext/framework/Miui-WindowManager-Shell.jar`)
picks the view model in three steps: Xiaomi's `MulWinSwitchDecorViewModel` when the MIUI shell
module is on (always, on HyperOS), else the desktop-mode view model if there is one, and
otherwise AOSP's freeform `CaptionWindowDecorViewModel`.

The module hooks this method inside SystemUI:

1. It lets the method return Xiaomi's view model as usual.
2. It calls the original method again with both `Optional`s empty. That builds the
   AOSP `CaptionWindowDecorViewModel`, with the same dependencies, and registers its
   init callback.
3. It hooks Xiaomi's `WindowDecorViewModel` methods (`onTaskOpening`,
   `onTaskChanging`, `onTaskClosing`, `onTaskInfoChanged`, `onTaskVanished`,
   `destroyWindowDecoration`). A task on a display of `TYPE_EXTERNAL` is sent to the
   stock view model. Everything else goes to Xiaomi.
4. `setFreeformTaskTransitionStarter` and `setSplitScreenController` are forwarded to
   the stock view model, which needs them for its buttons.
5. **No Android status bar on monitors (v1.1):** SystemUI's `MultiDisplayStatusBarStarter`
   gets the set of newly added displays and starts a status bar on each (Xiaomi already
   leaves out display 1, the rear screen). The collector
   `MultiDisplayStatusBarStarter$start$1$3.emit(set, …)` is hooked, and external displays
   are removed from that set. Maximized windows then reach the top edge, and their title
   bar is clickable. To keep the status bar: `setprop persist.sys.monitorcaption.keepstatusbar 1`,
   then restart SystemUI.
6. **Small corners (v1.2):** HyperOS rounds floating windows heavily. The rounding is drawn by
   the app's renderer and set from SystemUI with
   `WindowContainerTransaction.setMiWindowCornerRadii(token, float[8])`. For tasks on a monitor
   the module replaces those radii with 4 px (zeros, used during animations, pass through) and
   applies 4 px once when it takes a task over. Set another radius with
   `setprop persist.sys.monitorcaption.radius <px>` and restart SystemUI. Xiaomi's faint, more
   rounded shadow outline around the window stays.
7. For monitor tasks, it sets HyperOS's freeform scale back to 1.0:
   `WindowContainerTransaction.setMiuiFreeformInfoChange(token,
   MiuiFreeFormInfoChange.setMiuiFreeformScale(1f))` through the shell task organizer,
   plus `setScale(leash, 1, 1)` on the transition transactions.

On any exception it logs the error and leaves everything to Xiaomi until SystemUI
restarts. The layout `caption_window_decor` is in
`/system_ext/app/MiuiWMShellResources-install` (resource package 0x70).

## Monitor setting

Set the monitor's windowing mode to freeform: `cmd window set-display-windowing-mode -d <id> 5`.
New apps then open as windows, and maximized windows keep the title bar so they can be
restored. In fullscreen mode (1), a maximized window loses its title bar.

## Build and install

Normally you don't install it by hand. The Desktop Modus app bundles this module: building
`prepare-desktop-modus` builds it too, through `includeBuild`. The app's Prepare installs or
updates it when the installed versionCode is lower than the bundled one, then enables it with
both scopes, and a soft reboot activates it. **Bump `versionCode` in `module/build.gradle` with
every change**, or phones that have an older copy won't be updated.

Manually (scope `system/0` is the System Framework):

```
./gradlew :module:assembleDebug        # module/build/outputs/apk/debug/module-debug.apk
adb push module/build/outputs/apk/debug/module-debug.apk /data/local/tmp/mc.apk
su -c 'pm install -r /data/local/tmp/mc.apk'
/data/adb/modules/zygisk_vector/cli modules enable nl.tflabs.monitorcaption
/data/adb/modules/zygisk_vector/cli scope set nl.tflabs.monitorcaption com.android.systemui/0 system/0
kill $(pidof com.android.systemui)     # SystemUI restarts with the module
```

The Xposed API comes from `stubs/` at compile time only (classic API 82, as Vector
provides it). The log is in `/data/adb/lspd/log/modules_*.log` and in logcat under the
tag `MonitorCaption`.

**Off:** `cli modules disable nl.tflabs.monitorcaption`, or
`setprop persist.sys.monitorcaption.off 1`. Then restart SystemUI.

## Tested (2026-11-30)

- The stock title bar appears on monitor windows; phone windows are unchanged.
- Freeform scale 0.7 is set to 1.0, so windows draw at their real size.
- Resize works with the real mouse (checked by the user).
- Drag works with injected mouse events. They are scaled 2560/1440 by `input` itself,
  so the 1:1 behaviour with a real mouse still needs a check.
- Maximize, restore and close work. Minimize is not tested.
- No SystemUI crashes, and SystemUI stays at the phone's 480 dpi.
- v1.1: the monitor has no status bar. A maximized window's title bar sits at the very top,
  and restore and close work there (checked by injected clicks and by the user).

## Known limits

- Restore returns a full-screen-sized window, not the previous size. That is AOSP's
  caption behaviour.
- The decompiled source this is based on is in `phone-state/system-files/` (on the
  developer's PC only; Xiaomi's code is not redistributed here). A HyperOS
  update can change these classes; the module then logs that it found nothing and does
  nothing.

## System server part (v1.3–1.4, scope "System Framework")

- **Display-mode retry loop (heat):** with `ro.vendor.mi_sf.smart_display_mode_fast_switch=true`,
  `LocalDisplayAdapter$LocalDisplayDevice.rollbackDesiredDisplayModeSpecsIfNeeded` rolls back
  every mode request SurfaceFlinger rejects and resends it. Xiaomi's SurfaceFlinger rejects all
  requests for external displays, so this looped about 1000 times a second while a monitor was
  connected (thermal status 3). The rollback is skipped for non-internal displays.
- **MIUI Home nav window:** `MiuiTaskbarNavWindow_<display>` (TYPE_NAVIGATION_BAR, from the
  native `libapp_launcher.so`) relayouted about 65 times a second on the monitor
  ("relayout reason:configDiff"), which also made `MiuiRefreshRatePolicy` reset that often.
  `WindowManagerService.addWindow` refuses it on external displays (`ADD_INVALID_DISPLAY`).
  To keep it: `setprop persist.sys.monitorcaption.keepnavwindow 1` (read on every call).
- **Corners:** `WindowContainerImpl.updateMiWindowCornerRadii` gets the radius from
  `persist.sys.monitorcaption.radius` for windows on external displays. This also covers
  recreated tasks after a soft reboot, transitions and windowing-mode changes.

Result after the soft reboot (2026-11-30 23:35): system_server about 7% of a core (was 60%),
thermal status 0 (was 3), no display-mode, nav-window or refresh-rate log floods, phone
SystemUI and MIUI Home normal.

The Desktop Modus app sets the radius (Settings → External display) and checks the module
(Desktop check "Monitor Caption module": enabled, scope System UI + System Framework, radius).

## No title bar for maximized Termux:X11 (v1.5)

Termux:X11 ignores the caption insets, so on a maximized window the stock title bar covered the
top 40 px of the X screen (for example JetBrains' own window header with its menu and buttons).
Fullscreen tasks of packages in `persist.sys.monitorcaption.nocaption` (comma-separated, default
`com.termux.x11`, `-` = none) get no title bar. A restored (floating) Termux:X11 window still gets one.
SystemUI-side only: a SystemUI restart applies it.

## Keyboard covers the text field after a reopen (v1.8, system_server)

On HyperOS 4 / Android 17, after the keyboard was closed with a back-swipe and reopened, the app
(WhatsApp, for example) got the keyboard insets only about 3 s later, when HyperOS dropped the
refresh rate, or much later while typing. Until then the text field stayed behind the keyboard.
This happens with stock code: disabling HyperDesktop or this module made no difference.

Cause: on the reshow, `InsetsSourceProvider.updateControlForTarget` creates a new IME leash
(`mIsLeashInitialized=false`). The control is sent once a runnable from
`InsetsStateController.notifyPendingInsetsControlChanged` sees that leash's id, but the runnable
works on a copy of the ids made when it was posted. When it was posted before the new leash existed,
nothing is sent and nothing posts a new runnable until the next unrelated `notifyControlChanged`.

Fix: after `ImeInsetsSourceProvider.updateControlForTarget`, if the control's leash isn't initialized,
the module posts one `notifyControlChanged(target, provider)` on the window manager thread (under
the global lock, only if the control is still the same and still not initialized). Off switch,
read on every call: `setprop persist.sys.monitorcaption.noimefix 1`.
