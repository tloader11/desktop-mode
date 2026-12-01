// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;

/**
 * Everything persistent that was added to make the external monitor work well, and a way to undo
 * it all ("Restore stock" in Settings) or put it back ("Re-apply"). Each step is logged with its
 * undo command in phone-state/CHANGES.md of the project.
 *
 * <ul>
 *   <li>Monitor resolution: saved modes (app) and the DisplayPort driver filter.</li>
 *   <li>Monitor windowing mode (cmd window set-display-windowing-mode).</li>
 *   <li>MIUI Home's monitor desktop switched off (phone gestures fix, {@link Checks}).</li>
 *   <li>The Monitor Caption Vector module (stock title bars, no status bar on the monitor).</li>
 * </ul>
 * Not included: Smart Dock (dropped on purpose, not a monitor patch) and the desktop settings the
 * app already had before (freeform off, desktop on external displays, HyperDesktop).
 */
final class MonitorPatches {

    static final String MIUI_HOME_MONITOR = "com.miui.home/com.miui.home.launcher.SecondaryDisplayLauncher";
    static final String CAPTION_MODULE = "nl.tflabs.monitorcaption";
    private static final String VECTOR_CLI = "/data/adb/modules/zygisk_vector/cli";
    private static final String RESTART_SYSTEMUI = "p=$(pidof com.android.systemui); [ -n \"$p\" ] && kill $p; sleep 3; pidof com.android.systemui >/dev/null";

    private MonitorPatches() {
    }

    /** The module APK bundled in the app's assets (built from ../monitor-caption). */
    static final String CAPTION_ASSET = "monitor-caption.apk";
    /** Extracted copy of the bundled APK (null if missing) and its versionCode (0 if unknown). */
    static volatile String captionApkPath;
    static volatile long captionBundledVersion;

    /** versionCode of the installed module, 0 if it isn't installed. */
    static long captionInstalledVersion(RootShell.Logger log) {
        String out = RootShell.run("dumpsys package " + CAPTION_MODULE + " | grep -m1 -o 'versionCode=[0-9]*'", log, 15).out.trim();
        try {
            return out.startsWith("versionCode=") ? Long.parseLong(out.substring(12)) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Installs (or updates) the bundled module. pm reads it from /data/local/tmp because
     * system_server can't read the app's private files. Vector picks the new package up by itself;
     * system_server and System UI load the new code at the next soft reboot.
     */
    static RootShell.Result installCaption(RootShell.Logger log) {
        String src = captionApkPath;
        if (src == null) return RootShell.run("echo 'no bundled Monitor Caption APK'; exit 1", log, 5);
        return RootShell.run("T=/data/local/tmp/pdm-monitor-caption.apk\n"
                + "cp '" + src + "' \"$T\" && chmod 644 \"$T\" || exit 1\n"
                + "pm install -r \"$T\"; r=$?\nrm -f \"$T\"\n"
                + "[ $r = 0 ] && sleep 2\nexit $r", log, 90);
    }

    /** Property the module reads for the corner radius of monitor windows (px, -1 = HyperOS's). */
    static final String RADIUS_PROP = "persist.sys.monitorcaption.radius";

    /** Enables the module in Vector with both scopes and sets the radius (scope changes need a soft reboot). */
    static String captionSetupScript(int radius) {
        return VECTOR_CLI + " modules enable " + CAPTION_MODULE + "\n"
                + VECTOR_CLI + " scope set " + CAPTION_MODULE + " com.android.systemui/0 system/0\n"
                + "setprop " + RADIUS_PROP + " " + radius + "\n";
    }

    /** Applies a new corner radius right away (new and re-laid-out windows use it). */
    static RootShell.Result applyCornerRadius(int radius, RootShell.Logger log) {
        return RootShell.run("setprop " + RADIUS_PROP + " " + radius + "\n[ \"$(getprop " + RADIUS_PROP + ")\" = \"" + radius + "\" ]", log, 10);
    }

    /*
     * HyperDesktop's "Desktop keyboard shortcuts" (pref "shortcuts", default on) consume Alt+Tab,
     * Alt+F4, Win+D, Win+1-9, Win+Backspace, Win+P and Print Screen in system_server while a monitor
     * is connected, so they never reach Termux:X11. system_server reads the copy of its prefs that
     * Vector keeps under /data/misc/<random>/prefs/<pkg>/settings.xml and re-reads it every few
     * seconds (or on the APPLY_SETTINGS broadcast), so no reboot is needed.
     */
    private static final String HD_PKG = Checks.HYPERDESKTOP_PKG;
    private static final String HD_PREFS_DIR = "$(ls -dt /data/misc/*/prefs/" + HD_PKG + " 2>/dev/null | head -1)";

    /** Prints "absent" (not installed), "noprefs" (Vector has no prefs folder for it yet), "on" or "off". */
    static String hdShortcutsStateScript() {
        return "pm path " + HD_PKG + " >/dev/null 2>&1 || { echo absent; exit 0; }\n"
                + "d=" + HD_PREFS_DIR + "\n"
                + "[ -n \"$d\" ] || { echo noprefs; exit 0; }\n"
                + "grep -q '<boolean name=\"shortcuts\" value=\"false\"' \"$d/settings.xml\" 2>/dev/null && echo off || echo on\n";
    }

    /** Turns HyperDesktop's keyboard shortcuts on or off; exits non-zero if the value didn't stick. */
    static String hdShortcutsSetScript(boolean on) {
        String v = on ? "true" : "false";
        return "d=" + HD_PREFS_DIR + "\n"
                + "[ -n \"$d\" ] || exit 1\n"
                + "f=\"$d/settings.xml\"\n"
                + "am force-stop " + HD_PKG + "\n"
                + "[ -f \"$f\" ] || printf '%s\\n' '<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\" ?>' '<map>' '</map>' > \"$f\"\n"
                + "sed -i '/<boolean name=\"shortcuts\"/d' \"$f\"\n"
                + "sed -i 's#</map>#    <boolean name=\"shortcuts\" value=\"" + v + "\" />\\n</map>#' \"$f\"\n"
                + "chown $(stat -c %u:%g \"$d\") \"$f\"; chmod 664 \"$f\"; chcon u:object_r:xposed_data:s0 \"$f\"\n"
                + "am broadcast -a io.github.the_marox.hyperdesktop.APPLY_SETTINGS >/dev/null 2>&1\n"
                + "grep -q '<boolean name=\"shortcuts\" value=\"" + v + "\"' \"$f\"\n";
    }

    /** One line per step: "✓ …", "– … (skipped: why)" or "✗ … (failed)". */
    interface Progress {
        void line(String text);
    }

    static boolean restore(Context c, RootShell.Logger log, Progress p) {
        Settings.setStockMonitor(c, true);
        boolean ok = true;
        Monitor.Info mon = Monitor.read(log);

        // 1. Resolution: forget the saved modes and offer every mode again.
        Settings.clearMonitorModes(c);
        if (mon != null && mon.canChoose) {
            ok &= step(p, "Monitor resolution back to automatic", Monitor.setMode(null, log));
        } else {
            ok &= step(p, "Monitor resolution back to automatic", sh(log,
                    "[ -e /sys/kernel/debug/drm_dp/edid_modes ] || mount -t debugfs debugfs /sys/kernel/debug 2>/dev/null\n"
                            + "[ -w /sys/kernel/debug/drm_dp/edid_modes ] && echo '0 0 0 0' > /sys/kernel/debug/drm_dp/edid_modes\n"
                            + "true"));
        }

        // 2. Windowing mode: back to the display's default (only while it is connected).
        if (mon != null) {
            ok &= step(p, "Monitor window mode back to default",
                    sh(log, "cmd window set-display-windowing-mode -d " + mon.displayId + " 0"));
        } else {
            p.line("– Monitor window mode (skipped: monitor not connected; connect it and restore again)");
        }

        // 3. MIUI Home's own monitor desktop on again (manifest default).
        ok &= step(p, "MIUI Home's monitor desktop back on (phone gestures break again while a monitor is connected)",
                sh(log, "pm default-state --user 0 " + MIUI_HOME_MONITOR + " >/dev/null"));

        // 4. Monitor Caption module off (stays installed; Re-apply turns it on again).
        if (installed(log, CAPTION_MODULE)) {
            ok &= step(p, "Monitor Caption module off (Xiaomi's window controls and the status bar come back)",
                    sh(log, VECTOR_CLI + " modules disable " + CAPTION_MODULE));
        } else {
            p.line("– Monitor Caption module (skipped: not installed)");
        }

        // 5. HyperDesktop's keyboard shortcuts on again (its default).
        if (installed(log, HD_PKG)) {
            ok &= step(p, "HyperDesktop keyboard shortcuts back on (Alt+Tab, Alt+F4, Win+… go to HyperDesktop again)",
                    sh(log, hdShortcutsSetScript(true)));
        } else {
            p.line("– HyperDesktop keyboard shortcuts (skipped: HyperDesktop not installed)");
        }

        // 6. SystemUI picks up the module change and MIUI Home's desktop on restart.
        ok &= step(p, "System UI restarted", sh(log, RESTART_SYSTEMUI));
        return ok;
    }

    static boolean reapply(Context c, RootShell.Logger log, Progress p) {
        Settings.setStockMonitor(c, false);
        boolean ok = true;
        Monitor.Info mon = Monitor.read(log);

        ok &= step(p, "MIUI Home's monitor desktop off (keeps the phone gestures working)",
                sh(log, "pm disable --user 0 " + MIUI_HOME_MONITOR + " >/dev/null"));

        if (!installed(log, CAPTION_MODULE) && captionApkPath != null) {
            ok &= step(p, "Monitor Caption module installed (bundled v" + captionBundledVersion + ")", installCaption(log));
        }
        if (installed(log, CAPTION_MODULE)) {
            ok &= step(p, "Monitor Caption module on (stock title bars, no status bar on the monitor)", sh(log,
                    VECTOR_CLI + " modules enable " + CAPTION_MODULE + "\n"
                            + VECTOR_CLI + " scope set " + CAPTION_MODULE + " com.android.systemui/0 system/0"));
        } else {
            p.line("– Monitor Caption module (skipped: not installed; see monitor-caption/ in the project)");
        }

        if (installed(log, HD_PKG)) {
            ok &= step(p, "HyperDesktop keyboard shortcuts off (Alt+Tab, Alt+F4, Win+… go to Debian)",
                    sh(log, hdShortcutsSetScript(false)));
        }

        if (mon != null) {
            ok &= step(p, "Monitor opens apps as windows (maximized windows keep their title bar)",
                    sh(log, "cmd window set-display-windowing-mode -d " + mon.displayId + " " + Monitor.WINDOWING_FREEFORM));
        } else {
            p.line("– Monitor window mode (skipped: monitor not connected)");
        }

        ok &= step(p, "System UI restarted", sh(log, RESTART_SYSTEMUI));
        p.line("Resolution: choose it again on the Monitor card if you want a fixed mode.");
        return ok;
    }

    private static boolean step(Progress p, String name, RootShell.Result r) {
        p.line((r.ok() ? "✓ " : "✗ ") + name + (r.ok() ? "" : " (failed, see log)"));
        return r.ok();
    }

    private static RootShell.Result sh(RootShell.Logger log, String script) {
        return RootShell.run(script, log, 40);
    }

    private static boolean installed(RootShell.Logger log, String pkg) {
        return RootShell.run("pm path " + pkg, log, 10).out.contains("package:");
    }

    /** Lines for the Settings card: which patches are in place right now. */
    static List<String> status(RootShell.Logger log) {
        List<String> out = new ArrayList<>();
        RootShell.Result r = RootShell.run(
                "cmd package query-activities --brief --components --user 0 -a android.intent.action.MAIN "
                        + "-c android.intent.category.SECONDARY_HOME | grep -q '^com.miui.home/' && echo home=on || echo home=off\n"
                        + "[ -x " + VECTOR_CLI + " ] && " + VECTOR_CLI + " modules ls 2>/dev/null | grep '^" + CAPTION_MODULE + " ' | grep -o 'enabled\\|disabled' | sed 's/^/caption=/'\n"
                        + "echo hd=$(" + "\n" + hdShortcutsStateScript() + ")\n"
                        + "true", log, 15);
        if (r.out.contains("home=off")) out.add("MIUI Home's monitor desktop: off (patched)");
        else out.add("MIUI Home's monitor desktop: on (stock)");
        if (r.out.contains("caption=enabled")) out.add("Monitor Caption module: on");
        else if (r.out.contains("caption=disabled")) out.add("Monitor Caption module: off");
        else out.add("Monitor Caption module: not installed");
        if (r.out.contains("hd=off")) out.add("HyperDesktop keyboard shortcuts: off (patched)");
        else if (r.out.contains("hd=on")) out.add("HyperDesktop keyboard shortcuts: on (stock)");
        return out;
    }
}
