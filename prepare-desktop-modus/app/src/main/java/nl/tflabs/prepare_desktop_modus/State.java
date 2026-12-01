// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

/**
 * Persistent soft-reboot bookkeeping. Kept in device-protected storage so the receiver can read
 * it on LOCKED_BOOT_COMPLETED.
 */
final class State {

    static final int MAX_SOFT_REBOOT_ATTEMPTS = 2;

    private static final String FILE = "pdm_state";
    private static final String KEY_PENDING_VERIFY = "pending_verify";
    private static final String KEY_ATTEMPTS = "soft_reboot_attempts";
    private static final String KEY_LAST_SOFT_REBOOT = "last_soft_reboot_ms";
    private static final String KEY_KERNEL_BOOT = "kernel_boot_wall_ms";
    private static final long BOOT_TOLERANCE_MS = 2 * 60 * 1000;

    private State() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.createDeviceProtectedStorageContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /**
     * A soft reboot keeps the kernel running, so elapsedRealtime() keeps counting. If the derived
     * kernel boot time moved, there was a full reboot: temp root was re-done and old state is stale.
     */
    static void resetIfNewKernelBoot(Context c) {
        SharedPreferences p = prefs(c);
        long kernelBoot = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        long stored = p.getLong(KEY_KERNEL_BOOT, -1);
        if (stored < 0 || Math.abs(stored - kernelBoot) > BOOT_TOLERANCE_MS) {
            p.edit()
                    .putLong(KEY_KERNEL_BOOT, kernelBoot)
                    .putBoolean(KEY_PENDING_VERIFY, false)
                    .putInt(KEY_ATTEMPTS, 0)
                    .commit();
        }
    }

    static boolean pendingVerify(Context c) {
        return prefs(c).getBoolean(KEY_PENDING_VERIFY, false);
    }

    static int attempts(Context c) {
        return prefs(c).getInt(KEY_ATTEMPTS, 0);
    }

    static long lastSoftReboot(Context c) {
        return prefs(c).getLong(KEY_LAST_SOFT_REBOOT, 0);
    }

    /** Written synchronously: the process is killed moments later. */
    static void markSoftReboot(Context c) {
        SharedPreferences p = prefs(c);
        p.edit()
                .putBoolean(KEY_PENDING_VERIFY, true)
                .putInt(KEY_ATTEMPTS, p.getInt(KEY_ATTEMPTS, 0) + 1)
                .putLong(KEY_LAST_SOFT_REBOOT, System.currentTimeMillis())
                .commit();
    }

    /** Undo {@link #markSoftReboot} when the soft reboot could not be issued. */
    static void unmarkSoftReboot(Context c) {
        SharedPreferences p = prefs(c);
        p.edit()
                .putBoolean(KEY_PENDING_VERIFY, false)
                .putInt(KEY_ATTEMPTS, Math.max(0, p.getInt(KEY_ATTEMPTS, 0) - 1))
                .commit();
    }

    static void clearPending(Context c) {
        prefs(c).edit().putBoolean(KEY_PENDING_VERIFY, false).commit();
    }

    static void markAllOk(Context c) {
        prefs(c).edit().putBoolean(KEY_PENDING_VERIFY, false).putInt(KEY_ATTEMPTS, 0).commit();
    }
}
