// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

final class Notifier {

    static final String EXTRA_ACTION = "nl.tflabs.prepare_desktop_modus.ACTION";
    static final String ACTION_VERIFY = "verify";
    static final String ACTION_PREPARE = "prepare";

    private static final String CHANNEL = "desktop_setup";
    private static final int NOTIFICATION_ID = 1;

    private Notifier() {
    }

    /** Tapping opens MainActivity, which runs {@code action} (may be null: just open). */
    static void post(Context c, String title, String text, String action) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Desktop setup status", NotificationManager.IMPORTANCE_DEFAULT));

        Intent open = new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (action != null) open.putExtra(EXTRA_ACTION, action);
        PendingIntent pi = PendingIntent.getActivity(c, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        nm.notify(NOTIFICATION_ID, n); // silently dropped if POST_NOTIFICATIONS was denied
    }
}
