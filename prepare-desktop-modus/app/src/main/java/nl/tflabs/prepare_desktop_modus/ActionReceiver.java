// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.util.concurrent.Executors;

/** Notification buttons that need root but no screen of their own. */
public class ActionReceiver extends BroadcastReceiver {

    static final String SHOW_CHROOT = "nl.tflabs.prepare_desktop_modus.SHOW_CHROOT";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!SHOW_CHROOT.equals(intent.getAction())) return;
        PendingResult pending = goAsync();
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                LinuxSession.showChroot(line -> { });
            } finally {
                pending.finish();
            }
        });
    }
}
