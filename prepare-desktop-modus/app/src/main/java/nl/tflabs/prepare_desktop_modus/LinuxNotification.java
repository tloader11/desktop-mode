// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

/**
 * Ongoing notification while the Debian desktop and/or the Linux VM run: a reminder that they
 * use RAM and battery, with Open and Stop buttons. Stop opens the app, which asks first.
 */
final class LinuxNotification {

    private static final String CHANNEL = "linux_running";
    private static final int ID = 2;

    static final String ACTION_STOP_CHROOT = "confirm_stop_chroot";
    static final String ACTION_STOP_VM = "confirm_stop_vm";

    private LinuxNotification() {
    }

    /** Posts, updates or removes the notification to match {@code s}. */
    static void update(Context c, LinuxSession.State s) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (s == null || !s.anyRunning()) {
            nm.cancel(ID);
            return;
        }
        NotificationChannel ch = new NotificationChannel(CHANNEL, c.getString(R.string.notif_channel_running),
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);

        boolean desktop = s.chrootRunning();
        String title = desktop && s.vmRunning ? "Debian desktop and Linux VM running"
                : desktop ? "Debian desktop running" : "Linux VM running";
        java.util.List<String> parts = new java.util.ArrayList<>();
        if (desktop) parts.add("KDE Plasma in Termux:X11.");
        String health = LinuxSession.vmHealth(s);
        if (health != null) parts.add("VM: " + health + ".");
        parts.add("Uses RAM and battery until stopped.");
        String text = String.join(" ", parts);

        Notification.Builder b = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(openApp(c, null, 10));

        if (desktop) {
            Intent show = new Intent(c, ActionReceiver.class).setAction(ActionReceiver.SHOW_CHROOT);
            b.addAction(new Notification.Action.Builder(null, "Open desktop",
                    PendingIntent.getBroadcast(c, 11, show, PendingIntent.FLAG_IMMUTABLE)).build());
            b.addAction(new Notification.Action.Builder(null, s.vmRunning ? "Stop desktop" : "Stop",
                    openApp(c, ACTION_STOP_CHROOT, 12)).build());
        }
        if (s.vmRunning) {
            if (!desktop) {
                Intent terminal = new Intent(Intent.ACTION_MAIN)
                        .setComponent(new ComponentName(Checks.TERMINAL_PKG, Checks.TERMINAL_PKG + ".LauncherActivity"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                b.addAction(new Notification.Action.Builder(null, "Open Terminal",
                        PendingIntent.getActivity(c, 13, terminal, PendingIntent.FLAG_IMMUTABLE)).build());
            }
            b.addAction(new Notification.Action.Builder(null, desktop ? "Stop VM" : "Stop",
                    openApp(c, ACTION_STOP_VM, 14)).build());
        }
        nm.notify(ID, b.build()); // silently dropped if notifications are not allowed
    }

    private static PendingIntent openApp(Context c, String action, int requestCode) {
        Intent i = new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (action != null) i.putExtra(Notifier.EXTRA_ACTION, action);
        return PendingIntent.getActivity(c, requestCode, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
