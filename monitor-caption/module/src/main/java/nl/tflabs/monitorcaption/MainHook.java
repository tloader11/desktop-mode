// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.monitorcaption;

import android.app.ActivityManager;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.Log;
import android.view.Display;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Stock Android window title bars on external monitors (HyperOS).
 *
 * <p>HyperOS's window shell ({@code WMShellModule.provideWindowDecorViewModel}) always returns
 * Xiaomi's {@code MulWinSwitchDecorViewModel}. Its captions can't be moved or used with a mouse on
 * an external display (Xiaomi's gesture listeners only exist on the phone and rear screens). The
 * same method's last branch builds AOSP's {@code CaptionWindowDecorViewModel}: a title bar with
 * back / minimize / maximize / close and mouse dragging and resizing, without desktop mode.
 *
 * <p>This module builds that stock view model as well, and sends every window on an external
 * display to it. Windows on the phone and the rear screen stay with Xiaomi. On any error it gives
 * up for the rest of the SystemUI session and leaves everything to Xiaomi.
 *
 * <p>Off switch without uninstalling: {@code setprop persist.sys.monitorcaption.off 1}, then
 * restart SystemUI.
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "MonitorCaption";
    private static final String SYSTEMUI = "com.android.systemui";
    private static final String WM_SHELL_MODULE = "com.android.wm.shell.dagger.WMShellModule";
    /** Collector that starts a status bar on each newly added display with system decorations. */
    private static final String STATUS_BAR_STARTER_COLLECTOR =
            "com.android.systemui.statusbar.core.MultiDisplayStatusBarStarter$start$1$3";

    /** The methods of WindowDecorViewModel that are about one task (first argument: RunningTaskInfo). */
    private static final String[] TASK_METHODS = {
            "onTaskOpening", "onTaskChanging", "onTaskClosing", "onTaskInfoChanged",
            "onTaskVanished", "destroyWindowDecoration"};
    /** Setters the stock view model needs too (its buttons use the transition starter). */
    private static final String[] SETTERS = {"setFreeformTaskTransitionStarter", "setSplitScreenController"};

    private static volatile Object captionVm;
    private static volatile Context context;
    private static volatile boolean broken;
    private static volatile boolean xiaomiHooked;
    private static volatile boolean shellHooked;
    private static volatile boolean statusBarHooked;
    /** Tasks whose decoration is currently the stock caption. */
    private static final Set<Integer> stockTasks = ConcurrentHashMap.newKeySet();
    /** WindowContainerTokens of tasks on an external display (their corners are made small). */
    private static final Set<Object> monitorTokens = ConcurrentHashMap.newKeySet();
    /** Tasks that got the small corners once already. */
    private static final Set<Integer> corneredTasks = ConcurrentHashMap.newKeySet();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("android".equals(lpparam.packageName) && "android".equals(lpparam.processName)) {
            if (!offSwitch()) hookSystemServer(lpparam.classLoader);
            return;
        }
        if (!SYSTEMUI.equals(lpparam.packageName) || !SYSTEMUI.equals(lpparam.processName)) return;
        if (offSwitch()) {
            log("off (persist.sys.monitorcaption.off)");
            return;
        }
        hookStatusBarStarter(lpparam.classLoader);
        hookCornerRadii();
        Class<?> module = XposedHelpers.findClassIfExists(WM_SHELL_MODULE, lpparam.classLoader);
        if (module == null) return; // another class loader in SystemUI (plugins); the shell one is hooked
        if (shellHooked) return;
        shellHooked = true;
        Set<?> hooks = XposedBridge.hookAllMethods(module, "provideWindowDecorViewModel", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                onDecorViewModelProvided(param);
            }
        });
        log("hooked " + hooks.size() + " provideWindowDecorViewModel method(s)");
    }

    /**
     * No Android status bar on external monitors: it covers the top of maximized windows (and the
     * title bar of windows moved to the top edge). SystemUI's MultiDisplayStatusBarStarter gets the
     * set of newly added displays and starts a status bar on each; external displays are removed
     * from that set. Keep it with {@code setprop persist.sys.monitorcaption.keepstatusbar 1}.
     */
    private static void hookStatusBarStarter(ClassLoader classLoader) {
        if (statusBarHooked || prop("persist.sys.monitorcaption.keepstatusbar")) return;
        Class<?> collector = XposedHelpers.findClassIfExists(STATUS_BAR_STARTER_COLLECTOR, classLoader);
        if (collector == null) return;
        statusBarHooked = true;
        Set<?> hooks = XposedBridge.hookAllMethods(collector, "emit", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!(param.args[0] instanceof Set)) return;
                try {
                    Set<Object> kept = new java.util.LinkedHashSet<>();
                    for (Object id : (Set<?>) param.args[0]) {
                        if (id instanceof Integer && onExternalDisplay((Integer) id)) {
                            log("no status bar on external display " + id);
                        } else {
                            kept.add(id);
                        }
                    }
                    param.args[0] = kept;
                } catch (Throwable t) {
                    log("status bar filter failed, leaving it alone: " + t);
                }
            }
        });
        log("status bar filter: hooked " + hooks.size() + " method(s)");
    }

    private static volatile boolean rollbackLogged;

    /**
     * system_server: stop HyperOS's endless display-mode retry loop for external monitors.
     *
     * <p>With ro.vendor.mi_sf.smart_display_mode_fast_switch=true, LocalDisplayAdapter rolls a mode
     * request back when SurfaceFlinger rejects it, marks it invalid and asks for another traversal,
     * which sends it again. Xiaomi's SurfaceFlinger rejects every mode request for an external
     * display, so this repeats about 1000 times a second while a monitor is connected (thousands of
     * log lines per second, hot phone, a throttled GPU). The rollback is skipped for non-internal
     * displays: the rejected request then stays recorded and is not sent again.
     */
    private static void hookSystemServer(ClassLoader classLoader) {
        Class<?> device = XposedHelpers.findClassIfExists(
                "com.android.server.display.LocalDisplayAdapter$LocalDisplayDevice", classLoader);
        if (device == null) {
            log("system_server: LocalDisplayDevice not found, rollback loop fix not installed");
            return;
        }
        Set<?> hooks = XposedBridge.hookAllMethods(device, "rollbackDesiredDisplayModeSpecsIfNeeded", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    Object info = XposedHelpers.getObjectField(param.thisObject, "mStaticDisplayInfo");
                    if (info == null || !Boolean.FALSE.equals(XposedHelpers.getObjectField(info, "isInternal"))) return;
                    param.setResult(null);
                    if (!rollbackLogged) {
                        rollbackLogged = true;
                        log("system_server: skipping display mode rollback for an external display (stops the retry loop)");
                    }
                } catch (Throwable t) {
                    log("system_server: rollback check failed, leaving it alone: " + t);
                }
            }
        });
        log("system_server: rollback loop fix hooked " + hooks.size() + " method(s)");
        hookNavWindow(classLoader);
        hookServerCornerRadii(classLoader);
        hookImeLeashRace(classLoader);
        hookKeyCapture(classLoader);
    }

    private static volatile boolean keyCaptureLogged;
    private static final java.util.Map<String, Integer> uidCache = new ConcurrentHashMap<>();

    /**
     * system_server: give full keyboard to Termux:X11 (Alt+Tab, Meta/Win shortcuts go to the X
     * session instead of Android). Android 17's KeyGestureController skips its shortcuts for a
     * focused window that "captures keys" (CAPTURE_KEYBOARD) or "overrides system key behavior"
     * (OVERRIDE_SYSTEM_KEY_BEHAVIOR_IN_FOCUSED_WINDOW); those are meant for remote-desktop apps
     * but need system permissions. Both checks answer yes for windows of the packages in
     * {@code persist.sys.monitorcaption.keyapps} (default "com.termux.x11", "-" = none; read on
     * every key). Shortcuts handled before key capture (system-critical ones) stay with Android.
     */
    private static void hookKeyCapture(ClassLoader classLoader) {
        Class<?> kgc = XposedHelpers.findClassIfExists("com.android.server.input.KeyGestureController", classLoader);
        if (kgc == null) {
            log("system_server: KeyGestureController not found, key capture not installed");
            return;
        }
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (param.args.length < 1 || !(param.args[0] instanceof android.os.IBinder)) return;
                    Object wmi = XposedHelpers.getObjectField(param.thisObject, "mWindowManagerInternal");
                    Object info = XposedHelpers.callMethod(wmi, "getKeyInterceptionInfoFromToken", param.args[0]);
                    if (info == null) return;
                    Object uid = XposedHelpers.getObjectField(info, "windowOwnerUid");
                    if (!(uid instanceof Integer)) return;
                    Context c = (Context) XposedHelpers.getObjectField(param.thisObject, "mContext");
                    if (!isKeyApp(c, (Integer) uid)) return;
                    param.setResult(Boolean.TRUE);
                    if (!keyCaptureLogged) {
                        keyCaptureLogged = true;
                        log("system_server: keyboard shortcuts go to the focused X11 window (uid " + uid + ")");
                    }
                } catch (Throwable t) {
                    log("system_server: key capture check failed, leaving it alone: " + t);
                }
            }
        };
        int n = XposedBridge.hookAllMethods(kgc, "shouldInterceptShortcuts", hook).size()
                + XposedBridge.hookAllMethods(kgc, "canFocusedWindowCaptureKeys", hook).size();
        log("system_server: key capture hooked " + n + " method(s)");
        hookMiuiKeyPolicy(classLoader);
    }

    private static volatile boolean miuiKeyLogged;

    /**
     * system_server: HyperOS's own shortcut layer. KeyGestureController's first stage calls
     * BaseMiuiPhoneWindowManager.interceptKeyBeforeDispatching before the key-capture check,
     * and that one runs handleAltTab (sends SHOW_RECENT_APPS to Xiaomi's recents, which takes
     * focus, so Alt is cancelled and Tab never reaches the app). For the key apps, modifier keys
     * and Alt/Ctrl/Meta combinations go straight to the app; home, back, power and volume keys
     * keep HyperOS's handling.
     */
    private static void hookMiuiKeyPolicy(ClassLoader classLoader) {
        Class<?> pwm = XposedHelpers.findClassIfExists("com.android.server.policy.BaseMiuiPhoneWindowManager", classLoader);
        if (pwm == null) {
            log("system_server: BaseMiuiPhoneWindowManager not found, HyperOS shortcuts not bypassed");
            return;
        }
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (param.args.length < 2 || !(param.args[0] instanceof android.os.IBinder)
                            || !(param.args[1] instanceof android.view.KeyEvent)) return;
                    android.view.KeyEvent ev = (android.view.KeyEvent) param.args[1];
                    int code = ev.getKeyCode();
                    switch (code) {
                        case 3: case 4: case 24: case 25: case 26: case 164:
                            return; // home, back, volume, power, mute
                    }
                    boolean shortcut = android.view.KeyEvent.isModifierKey(code)
                            || ev.isAltPressed() || ev.isCtrlPressed() || ev.isMetaPressed();
                    if (!shortcut) return;
                    Object wmi = XposedHelpers.getObjectField(param.thisObject, "mWindowManagerInternal");
                    Object info = XposedHelpers.callMethod(wmi, "getKeyInterceptionInfoFromToken", param.args[0]);
                    if (info == null) return;
                    Object uid = XposedHelpers.getObjectField(info, "windowOwnerUid");
                    if (!(uid instanceof Integer)) return;
                    Context c = (Context) XposedHelpers.getObjectField(param.thisObject, "mContext");
                    if (!isKeyApp(c, (Integer) uid)) return;
                    Class<?> rt = ((Method) param.method).getReturnType();
                    if (rt == boolean.class) param.setResult(Boolean.FALSE);
                    else if (rt == long.class) param.setResult(0L);
                    else return;
                    if (!miuiKeyLogged) {
                        miuiKeyLogged = true;
                        log("system_server: HyperOS shortcut layer passes keys to the X11 window (key " + code + ")");
                    }
                } catch (Throwable t) {
                    log("system_server: HyperOS key check failed, leaving it alone: " + t);
                }
            }
        };
        int n = XposedBridge.hookAllMethods(pwm, "interceptKeyBeforeDispatching", hook).size();
        log("system_server: HyperOS key policy hooked " + n + " method(s)");
    }

    private static boolean isKeyApp(Context c, int uid) {
        String list;
        try {
            list = (String) Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class)
                    .invoke(null, "persist.sys.monitorcaption.keyapps", "com.termux.x11");
        } catch (Throwable t) {
            list = "com.termux.x11";
        }
        for (String pkg : list.split(",")) {
            pkg = pkg.trim();
            if (pkg.isEmpty() || pkg.equals("-")) continue;
            Integer appUid = uidCache.get(pkg);
            if (appUid == null) {
                try {
                    appUid = c.getPackageManager().getPackageUid(pkg, 0);
                    uidCache.put(pkg, appUid);
                } catch (Throwable t) {
                    continue;
                }
            }
            if (appUid == uid) return true;
        }
        return false;
    }

    private static volatile boolean serverCornerLogged;

    /**
     * system_server: every corner change for a window container goes through MIUI's
     * WindowContainerImpl.updateMiWindowCornerRadii(radii, callback) on its way to the app's windows
     * (also when a task is recreated, at transitions and windowing mode changes). For containers on
     * an external display the radii are replaced by {@link #cornerRadius()}; zeros pass through.
     * This covers the cases the SystemUI-side hook misses (e.g. right after a soft reboot).
     */
    private static void hookServerCornerRadii(ClassLoader classLoader) {
        Class<?> impl = XposedHelpers.findClassIfExists("com.android.server.wm.WindowContainerImpl", classLoader);
        if (impl == null) {
            log("system_server: WindowContainerImpl not found, server corner fix not installed");
            return;
        }
        Set<?> hooks = XposedBridge.hookAllMethods(impl, "updateMiWindowCornerRadii", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (param.args.length < 1 || !(param.args[0] instanceof float[]) || cornerRadius() < 0) return;
                    float[] radii = (float[]) param.args[0];
                    boolean anyRounded = false;
                    for (float r : radii) if (r > 0f) anyRounded = true;
                    if (!anyRounded) return;
                    Object win = XposedHelpers.getObjectField(param.thisObject, "mWin");
                    Object dc = win == null ? null : XposedHelpers.callMethod(win, "getDisplayContent");
                    Object display = dc == null ? null : XposedHelpers.callMethod(dc, "getDisplay");
                    if (!(display instanceof Display)) return;
                    Object type = XposedHelpers.callMethod(display, "getType");
                    if (!(type instanceof Integer) || (Integer) type != 2) return; // Display.TYPE_EXTERNAL
                    param.args[0] = radii(radii.length);
                    if (!serverCornerLogged) {
                        serverCornerLogged = true;
                        log("system_server: " + cornerRadius() + " px corners for windows on external displays");
                    }
                } catch (Throwable t) {
                    log("system_server: corner check failed, leaving it alone: " + t);
                }
            }
        });
        log("system_server: corner fix hooked " + hooks.size() + " method(s)");
    }

    private static volatile boolean navBlockLogged;

    /**
     * system_server: refuse MIUI Home's gesture navigation window ("MiuiTaskbarNavWindow_<display>",
     * TYPE_NAVIGATION_BAR) on external monitors. It is a 1 px window that relayouts about 65 times a
     * second there ("relayout reason:configDiff"), which keeps system_server, SurfaceFlinger and
     * MIUI Home busy (and makes MiuiRefreshRatePolicy reset as often). A monitor without touch has
     * no use for it. Checked on every call, so {@code setprop persist.sys.monitorcaption.keepnavwindow 1}
     * turns it off at once (the window comes back when MIUI Home restarts).
     */
    private static void hookNavWindow(ClassLoader classLoader) {
        Class<?> wms = XposedHelpers.findClassIfExists("com.android.server.wm.WindowManagerService", classLoader);
        if (wms == null) {
            log("system_server: WindowManagerService not found, nav window fix not installed");
            return;
        }
        Set<?> hooks = XposedBridge.hookAllMethods(wms, "addWindow", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    android.view.WindowManager.LayoutParams attrs = null;
                    for (Object a : param.args) {
                        if (a instanceof android.view.WindowManager.LayoutParams) {
                            attrs = (android.view.WindowManager.LayoutParams) a;
                            break;
                        }
                    }
                    if (attrs == null || attrs.type != 2019) return; // TYPE_NAVIGATION_BAR (hidden in the SDK)
                    if (!"com.miui.home".equals(attrs.packageName)) return;
                    String title = String.valueOf(attrs.getTitle());
                    if (!title.startsWith("MiuiTaskbarNavWindow_")) return;
                    int displayId = Integer.parseInt(title.substring("MiuiTaskbarNavWindow_".length()).trim());
                    if (prop("persist.sys.monitorcaption.keepnavwindow")) return;
                    Context c = (Context) XposedHelpers.getObjectField(param.thisObject, "mContext");
                    if (!isExternal(c, displayId)) return;
                    param.setResult(-9); // WindowManagerGlobal.ADD_INVALID_DISPLAY
                    if (!navBlockLogged) {
                        navBlockLogged = true;
                        log("system_server: refused " + title + " (MIUI Home nav window on an external display)");
                    }
                } catch (Throwable t) {
                    log("system_server: nav window check failed, leaving it alone: " + t);
                }
            }
        });
        log("system_server: nav window fix hooked " + hooks.size() + " method(s)");
    }

    private static volatile int imeNudges;

    /**
     * system_server: the keyboard sometimes covers the app's text field for seconds after it is
     * reopened (seen in WhatsApp after a back-swipe closed it).
     *
     * <p>On a reshow, {@code InsetsSourceProvider.updateControlForTarget} creates a new animation
     * leash for the IME, sets {@code mIsLeashInitialized = false} and records the leash's id with
     * {@code InsetsStateController.notifySurfaceTransactionReady}. The control is only sent to the
     * app once a runnable from {@code notifyPendingInsetsControlChanged} (run after the next
     * prepareSurfaces) sees that id. That runnable works on a copy of the ids made when it was
     * posted; when it was posted before the new leash existed, the id doesn't match, the IME stays
     * pending and no new runnable is posted. The app then gets the keyboard insets only at the next
     * unrelated {@code notifyControlChanged}, for example when HyperOS drops the refresh rate about
     * 3 s after the last touch, or much later while the user keeps typing.
     *
     * <p>Fix: when the IME's {@code updateControlForTarget} leaves a control whose leash isn't
     * initialized, post one {@code notifyControlChanged} for it on the window manager thread. That
     * posts a fresh runnable whose copy includes the new id. Off switch, checked on every call:
     * {@code setprop persist.sys.monitorcaption.noimefix 1}.
     */
    private static void hookImeLeashRace(ClassLoader classLoader) {
        Class<?> ime = XposedHelpers.findClassIfExists("com.android.server.wm.ImeInsetsSourceProvider", classLoader);
        if (ime == null) {
            log("system_server: ImeInsetsSourceProvider not found, IME leash fix not installed");
            return;
        }
        Set<?> hooks = XposedBridge.hookAllMethods(ime, "updateControlForTarget", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (prop("persist.sys.monitorcaption.noimefix")) return;
                    final Object provider = param.thisObject;
                    final Object control = XposedHelpers.getObjectField(provider, "mControl");
                    final Object target = XposedHelpers.getObjectField(provider, "mControlTarget");
                    if (control == null || target == null) return;
                    if (XposedHelpers.getBooleanField(provider, "mIsLeashInitialized")) return;
                    Object displayContent = XposedHelpers.getObjectField(provider, "mDisplayContent");
                    final Object wms = XposedHelpers.getObjectField(displayContent, "mWmService");
                    android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(wms, "mH");
                    h.post(() -> {
                        try {
                            Object lock = XposedHelpers.getObjectField(wms, "mGlobalLock");
                            synchronized (lock) {
                                // Only if nothing else has sent this control in the meantime.
                                if (XposedHelpers.getObjectField(provider, "mControl") != control) return;
                                if (XposedHelpers.getObjectField(provider, "mControlTarget") != target) return;
                                if (XposedHelpers.getBooleanField(provider, "mIsLeashInitialized")) return;
                                Object state = XposedHelpers.getObjectField(provider, "mStateController");
                                XposedHelpers.callMethod(state, "notifyControlChanged", target, provider);
                            }
                            int n = ++imeNudges;
                            if (n <= 3 || n % 100 == 0) {
                                log("system_server: re-sent IME control with its new leash (" + n + "x)");
                            }
                        } catch (Throwable t) {
                            log("system_server: IME leash fix failed, leaving it alone: " + t);
                        }
                    });
                } catch (Throwable t) {
                    log("system_server: IME leash check failed, leaving it alone: " + t);
                }
            }
        });
        log("system_server: IME leash fix hooked " + hooks.size() + " method(s)");
    }

    private static boolean isExternal(Context c, int displayId) {
        if (c == null || displayId == Display.DEFAULT_DISPLAY) return false;
        Display display = c.getSystemService(DisplayManager.class).getDisplay(displayId);
        if (display == null) return false;
        Object type = XposedHelpers.callMethod(display, "getType");
        return type instanceof Integer && (Integer) type == 2; // Display.TYPE_EXTERNAL
    }

    /** Builds the stock caption view model next to Xiaomi's and starts routing. */
    private static void onDecorViewModelProvided(XC_MethodHook.MethodHookParam param) {
        Object xiaomiVm = param.getResult();
        if (xiaomiVm == null || captionVm != null || broken) return;
        String vmClass = xiaomiVm.getClass().getName();
        if (vmClass.endsWith(".CaptionWindowDecorViewModel")) {
            log("shell already uses the stock caption; nothing to do");
            return;
        }
        try {
            // Same arguments, but both Optionals empty: the method then falls through to
            // "new CaptionWindowDecorViewModel(...)" (and registers its init callback).
            Class<?>[] types = ((Method) param.method).getParameterTypes();
            Object[] args = param.args.clone();
            int optionals = 0;
            for (int i = 0; i < types.length; i++) {
                if (types[i] == Optional.class) {
                    args[i] = Optional.empty();
                    optionals++;
                }
            }
            if (optionals != 2) {
                log("unexpected provideWindowDecorViewModel signature (" + optionals + " Optionals), not touching it");
                return;
            }
            Object stock = XposedBridge.invokeOriginalMethod(param.method, null, args);
            if (stock == null || !stock.getClass().getName().endsWith(".CaptionWindowDecorViewModel")) {
                log("expected CaptionWindowDecorViewModel, got " + (stock == null ? "null" : stock.getClass().getName()));
                return;
            }
            context = (Context) args[0];
            captionVm = stock;
            hookXiaomi(xiaomiVm.getClass());
            log("stock caption ready for external displays (Xiaomi view model: " + vmClass + ")");
        } catch (Throwable t) {
            fail("setting up the stock caption", t);
        }
    }

    private static void hookXiaomi(Class<?> xiaomiClass) throws NoSuchMethodException {
        if (xiaomiHooked) return;
        xiaomiHooked = true;
        Method xiaomiDestroy = xiaomiClass.getMethod("destroyWindowDecoration", ActivityManager.RunningTaskInfo.class);
        for (String name : TASK_METHODS) {
            for (Method m : xiaomiClass.getMethods()) {
                if (!m.getName().equals(name)) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 0 || p[0] != ActivityManager.RunningTaskInfo.class) continue;
                XposedBridge.hookMethod(m, new RouteHook(name, xiaomiDestroy));
            }
        }
        for (String name : SETTERS) {
            for (Method m : xiaomiClass.getMethods()) {
                if (!m.getName().equals(name) || m.getParameterTypes().length != 1) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Object stock = captionVm;
                        if (stock == null || broken) return;
                        try {
                            findMethod(stock, name, 1).invoke(stock, param.args);
                        } catch (Throwable t) {
                            fail(name, t);
                        }
                    }
                });
            }
        }
    }

    /** Sends one WindowDecorViewModel call either to the stock caption (external display) or to Xiaomi. */
    private static final class RouteHook extends XC_MethodHook {
        private final String name;
        private final Method xiaomiDestroy;

        RouteHook(String name, Method xiaomiDestroy) {
            this.name = name;
            this.xiaomiDestroy = xiaomiDestroy;
        }

        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            Object stock = captionVm;
            if (stock == null || broken || !(param.args[0] instanceof ActivityManager.RunningTaskInfo)) return;
            ActivityManager.RunningTaskInfo task = (ActivityManager.RunningTaskInfo) param.args[0];
            int taskId = task.taskId;
            try {
                if (onExternalDisplay(displayIdOf(task))) {
                    boolean creates = name.equals("onTaskOpening") || name.equals("onTaskChanging");
                    if (!name.equals("destroyWindowDecoration") && !name.equals("onTaskVanished") && noCaption(task)) {
                        // Maximized app that draws its own top edge (Termux:X11): no title bar over it.
                        if (stockTasks.remove(taskId)) findMethod(stock, "destroyWindowDecoration", 1).invoke(stock, task);
                        param.setResult(name.equals("onTaskOpening") ? Boolean.FALSE : null);
                        return;
                    }
                    if (creates && !stockTasks.contains(taskId)) {
                        // The task may still have Xiaomi's caption (it was opened elsewhere): remove it.
                        try {
                            XposedBridge.invokeOriginalMethod(xiaomiDestroy, param.thisObject, new Object[]{task});
                        } catch (Throwable ignored) {
                        }
                    }
                    Object token = android.app.TaskInfo.class.getField("token").get(task);
                    if (name.equals("destroyWindowDecoration") || name.equals("onTaskVanished")) {
                        if (token != null) monitorTokens.remove(token);
                        corneredTasks.remove(taskId);
                    } else {
                        unscale(task, param.args);
                        if (token != null) monitorTokens.add(token);
                        if (token != null && corneredTasks.add(taskId)) setSmallCorners(token);
                    }
                    Object result = findMethod(stock, name, param.args.length).invoke(stock, param.args);
                    if (creates) stockTasks.add(taskId);
                    if (name.equals("destroyWindowDecoration")) stockTasks.remove(taskId);
                    param.setResult(result);
                } else if (stockTasks.remove(taskId)) {
                    Object token = android.app.TaskInfo.class.getField("token").get(task);
                    if (token != null) monitorTokens.remove(token);
                    corneredTasks.remove(taskId);
                    // Moved from the monitor to the phone: drop the stock caption, then let Xiaomi decorate it.
                    findMethod(stock, "destroyWindowDecoration", 1).invoke(stock, task);
                }
            } catch (Throwable t) {
                fail(name + " for task " + taskId, t);
            }
        }
    }

    /**
     * Apps that get no title bar while maximized on a monitor. Termux:X11 ignores the caption
     * insets, so the bar covers the top 40 px of the X screen (e.g. JetBrains' own window header).
     * Comma-separated packages in {@code persist.sys.monitorcaption.nocaption}; default
     * "com.termux.x11"; "-" = none. Restored (floating) windows still get the title bar.
     */
    private static boolean noCaption(ActivityManager.RunningTaskInfo task) {
        try {
            Object mode = XposedHelpers.callMethod(task, "getWindowingMode");
            if (!(mode instanceof Integer) || (Integer) mode != 1) return false; // only fullscreen
            android.content.ComponentName top = task.topActivity != null ? task.topActivity : task.baseActivity;
            if (top == null) return false;
            String list = (String) Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class)
                    .invoke(null, "persist.sys.monitorcaption.nocaption", "com.termux.x11");
            for (String pkg : list.split(",")) {
                if (pkg.trim().equals(top.getPackageName())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * HyperOS rounds its floating windows a lot (drawn by the app's renderer, set per task with
     * {@code WindowContainerTransaction.setMiWindowCornerRadii(token, float[8])} from SystemUI).
     * On the monitor that rounding hides the close button's corner. Any radii SystemUI sets for a
     * monitor task are replaced by {@link #cornerRadius()} (0 = square, as used during animations,
     * is left alone).
     */
    private static void hookCornerRadii() {
        try {
            Class<?> wct = Class.forName("android.window.WindowContainerTransaction");
            Set<?> hooks = XposedBridge.hookAllMethods(wct, "setMiWindowCornerRadii", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length < 2 || !(param.args[1] instanceof float[]) || cornerRadius() < 0) return;
                    if (!monitorTokens.contains(param.args[0])) return;
                    float[] radii = (float[]) param.args[1];
                    boolean anyRounded = false;
                    for (float r : radii) if (r > 0f) anyRounded = true;
                    if (anyRounded) param.args[1] = radii(radii.length);
                }
            });
            log("corner radius hook: " + hooks.size() + " method(s), " + cornerRadius() + " px on monitors");
        } catch (Throwable t) {
            log("corner radius hook not installed: " + t);
        }
    }

    private static float[] radii(int length) {
        float[] out = new float[length <= 0 ? 8 : length];
        java.util.Arrays.fill(out, Math.max(0f, cornerRadius()));
        return out;
    }

    /**
     * Corner radius for windows on a monitor, in px ({@code persist.sys.monitorcaption.radius},
     * default 4; set by Desktop Modus → Settings). Negative: keep HyperOS's own rounding.
     */
    private static float cornerRadius() {
        try {
            Object v = Class.forName("android.os.SystemProperties")
                    .getMethod("getInt", String.class, int.class)
                    .invoke(null, "persist.sys.monitorcaption.radius", 4);
            return (Integer) v; // negative = leave HyperOS's rounding alone
        } catch (Throwable t) {
            return 4f;
        }
    }

    /** Applies the small corners to a task right away (it may still have Xiaomi's large ones). */
    private static void setSmallCorners(Object token) {
        if (cornerRadius() < 0) return;
        try {
            Object wct = Class.forName("android.window.WindowContainerTransaction").getConstructor().newInstance();
            XposedHelpers.callMethod(wct, "setMiWindowCornerRadii", token, radii(8));
            XposedHelpers.callMethod(XposedHelpers.getObjectField(captionVm, "mTaskOrganizer"), "applyTransaction", wct);
        } catch (Throwable t) {
            log("could not set small corners: " + t);
        }
    }

    /**
     * HyperOS shrinks its floating windows with a "freeform scale" (phone-sized windows drawn
     * smaller). On a monitor that makes them tiny and makes the stock drag code move them by
     * 1/scale. Sets the scale back to 1 (system side, plus the surface in the given transactions).
     */
    private static void unscale(ActivityManager.RunningTaskInfo task, Object[] args) throws Throwable {
        Object info = XposedHelpers.getObjectField(task, "miuiFreeFormStackInfo");
        if (info == null) return;
        Object scale = XposedHelpers.getObjectField(info, "freeFormScale");
        if (!(scale instanceof Float) || Math.abs((Float) scale - 1f) < 0.01f) return;
        int taskId = task.taskId;
        Class<?> changeClass = Class.forName("miui.app.MiuiFreeFormManager$MiuiFreeFormInfoChange");
        Object change = changeClass.getConstructor().newInstance();
        XposedHelpers.callMethod(change, "setMiuiFreeformScale", 1.0f);
        Object wct = Class.forName("android.window.WindowContainerTransaction").getConstructor().newInstance();
        Object token = android.app.TaskInfo.class.getField("token").get(task);
        XposedHelpers.callMethod(wct, "setMiuiFreeformInfoChange", token, change);
        XposedHelpers.callMethod(XposedHelpers.getObjectField(captionVm, "mTaskOrganizer"), "applyTransaction", wct);
        // onTaskOpening/onTaskChanging(task, leash, startT, finishT): reset the surface scale too.
        if (args.length >= 4 && args[1] instanceof android.view.SurfaceControl) {
            android.view.SurfaceControl leash = (android.view.SurfaceControl) args[1];
            for (int i = 2; i < 4; i++) {
                if (args[i] instanceof android.view.SurfaceControl.Transaction) {
                    ((android.view.SurfaceControl.Transaction) args[i]).setScale(leash, 1f, 1f);
                }
            }
        }
        log("task " + taskId + ": freeform scale " + scale + " -> 1.0");
    }

    /** True for a connected external (HDMI/DisplayPort) monitor; false for the phone and the rear screen. */
    private static boolean onExternalDisplay(int displayId) {
        if (displayId == Display.DEFAULT_DISPLAY) return false;
        Context c = context;
        if (c == null) c = appContext();
        if (c == null) return false;
        Display display = c.getSystemService(DisplayManager.class).getDisplay(displayId);
        if (display == null) return false;
        Object type = XposedHelpers.callMethod(display, "getType");
        return type instanceof Integer && (Integer) type == 2; // Display.TYPE_EXTERNAL
    }

    private static volatile java.lang.reflect.Field displayIdField;

    /** TaskInfo.displayId (hidden in the SDK; SystemUI may read it). */
    private static int displayIdOf(ActivityManager.RunningTaskInfo task) throws ReflectiveOperationException {
        java.lang.reflect.Field f = displayIdField;
        if (f == null) {
            f = android.app.TaskInfo.class.getField("displayId");
            displayIdField = f;
        }
        return f.getInt(task);
    }

    private static boolean offSwitch() {
        return prop("persist.sys.monitorcaption.off");
    }

    private static boolean prop(String name) {
        try {
            Object v = Class.forName("android.os.SystemProperties")
                    .getMethod("getBoolean", String.class, boolean.class)
                    .invoke(null, name, false);
            return Boolean.TRUE.equals(v);
        } catch (Throwable t) {
            return false;
        }
    }

    private static Context appContext() {
        try {
            return (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method findMethod(Object target, String name, int argCount) throws NoSuchMethodException {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(name) && m.getParameterTypes().length == argCount) return m;
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + name + "/" + argCount);
    }

    /** Stops routing for this SystemUI session: everything goes back to Xiaomi. */
    private static void fail(String what, Throwable t) {
        broken = true;
        log("ERROR in " + what + "; external displays go back to Xiaomi's captions until SystemUI restarts");
        XposedBridge.log(t);
        Log.e(TAG, what, t);
    }

    private static void log(String msg) {
        XposedBridge.log("[" + TAG + "] " + msg);
        Log.i(TAG, msg);
    }
}
