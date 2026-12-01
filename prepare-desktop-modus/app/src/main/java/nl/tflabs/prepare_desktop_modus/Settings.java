// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.content.Context;
import android.content.SharedPreferences;

/** User settings (Settings screen). {@link #apply} copies them to where the checks read them. */
final class Settings {

    private static final String PREFS = "settings";
    private static final String VM_MEMORY = "vm_memory_mib";
    private static final String WATERMARK = "watermark_scale_factor";
    private static final String AUTO_CHECK = "auto_check";
    private static final String CHARGE_LIMIT = "charge_limit_80";
    private static final String MONITOR_MODE = "monitor_mode:";
    private static final String MONITOR_MODE_ATTEMPT = "monitor_mode_attempt";
    private static final String STOCK_MONITOR = "stock_monitor";
    private static final String MONITOR_RADIUS = "monitor_corner_radius";

    /** Window corner radius on the monitor in px (Monitor Caption module); -1 = HyperOS's own rounding. */
    static final int[] MONITOR_RADIUS_OPTIONS = {0, 4, 8, 16, -1};
    static final int DEFAULT_MONITOR_RADIUS = 4;

    /** Linux Terminal VM sizes offered, in MiB. 4 GB and up rely on huge pages (Terminal Prepare). */
    static final int[] VM_MEMORY_OPTIONS = {1024, 2048, 3072, 4096, 5120, 6144};
    static final int DEFAULT_VM_MEMORY = 4096;

    /** vm.watermark_scale_factor options: the share of RAM (in 0.01 %) Android keeps truly free. */
    static final int[] WATERMARK_OPTIONS = {150, 300, 500};
    static final int DEFAULT_WATERMARK = 300;

    private Settings() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static int vmMemoryMib(Context c) {
        return prefs(c).getInt(VM_MEMORY, DEFAULT_VM_MEMORY);
    }

    static int watermark(Context c) {
        return prefs(c).getInt(WATERMARK, DEFAULT_WATERMARK);
    }

    /** Run the desktop check every time the app opens. */
    static boolean autoCheck(Context c) {
        return prefs(c).getBoolean(AUTO_CHECK, true);
    }

    static void setVmMemoryMib(Context c, int mib) {
        prefs(c).edit().putInt(VM_MEMORY, mib).apply();
        apply(c);
    }

    static void setWatermark(Context c, int factor) {
        prefs(c).edit().putInt(WATERMARK, factor).apply();
        apply(c);
    }

    /** Stop charging at 80 % (Battery.java). */
    static boolean chargeLimit(Context c) {
        return prefs(c).getBoolean(CHARGE_LIMIT, false);
    }

    static void setChargeLimit(Context c, boolean on) {
        prefs(c).edit().putBoolean(CHARGE_LIMIT, on).apply();
    }

    /** Chosen resolution for a monitor, by its name ("2560x1440@60"), or null for the phone's choice. */
    static String monitorMode(Context c, String monitorName) {
        return prefs(c).getString(MONITOR_MODE + monitorName, null);
    }

    static void setMonitorMode(Context c, String monitorName, String key) {
        SharedPreferences.Editor e = prefs(c).edit();
        if (key == null) e.remove(MONITOR_MODE + monitorName);
        else e.putString(MONITOR_MODE + monitorName, key);
        e.remove(MONITOR_MODE_ATTEMPT).apply();
    }

    /** Last automatic re-apply ("bootId|monitor|mode"), so it is tried once per boot. */
    static String monitorModeAttempt(Context c) {
        return prefs(c).getString(MONITOR_MODE_ATTEMPT, "");
    }

    static void setMonitorModeAttempt(Context c, String attempt) {
        prefs(c).edit().putString(MONITOR_MODE_ATTEMPT, attempt).apply();
    }

    /** Forgets the chosen resolution of every monitor. */
    static void clearMonitorModes(Context c) {
        SharedPreferences.Editor e = prefs(c).edit();
        for (String key : prefs(c).getAll().keySet()) {
            if (key.startsWith(MONITOR_MODE)) e.remove(key);
        }
        e.remove(MONITOR_MODE_ATTEMPT).apply();
    }

    /**
     * True after "Restore stock" (Settings → External display): the checks then leave the monitor
     * patches alone instead of applying them again (MonitorPatches).
     */
    static boolean stockMonitor(Context c) {
        return prefs(c).getBoolean(STOCK_MONITOR, false);
    }

    static void setStockMonitor(Context c, boolean on) {
        prefs(c).edit().putBoolean(STOCK_MONITOR, on).apply();
        apply(c);
    }

    static int monitorCornerRadius(Context c) {
        return prefs(c).getInt(MONITOR_RADIUS, DEFAULT_MONITOR_RADIUS);
    }

    /** Saves the radius; the caller applies it with {@link MonitorPatches#applyCornerRadius}. */
    static void setMonitorCornerRadius(Context c, int px) {
        prefs(c).edit().putInt(MONITOR_RADIUS, px).apply();
        apply(c);
    }

    static void setAutoCheck(Context c, boolean on) {
        prefs(c).edit().putBoolean(AUTO_CHECK, on).apply();
    }

    static void apply(Context c) {
        Checks.vmMemoryMib = vmMemoryMib(c);
        Checks.watermarkScaleFactor = watermark(c);
        Checks.stockMonitor = stockMonitor(c);
        Checks.monitorCornerRadius = monitorCornerRadius(c);
    }

    /** "4 GB" / "3 GB" for a size in MiB. */
    static String gb(int mib) {
        return mib % 1024 == 0 ? (mib / 1024) + " GB" : String.format(java.util.Locale.US, "%.1f GB", mib / 1024f);
    }
}
