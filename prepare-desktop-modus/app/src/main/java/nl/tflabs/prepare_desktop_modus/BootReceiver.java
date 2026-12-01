// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * After our soft reboot, system_server re-broadcasts BOOT_COMPLETED. Root work is not done here
 * (zygote/modules are still settling and the time budget is short); instead the user gets a
 * notification that opens the app and runs the verification.
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            return;
        }
        State.resetIfNewKernelBoot(context);
        // Charge limit: the charger driver forgets it at every boot. Root survives a soft reboot,
        // so re-apply it here (only after unlock: settings live in credential-encrypted storage).
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) && Settings.chargeLimit(context)) {
            PendingResult pending = goAsync();
            new Thread(() -> {
                try {
                    Battery.enforce(context, line -> { });
                } finally {
                    pending.finish();
                }
            }).start();
        }
        if (!State.pendingVerify(context)) return;
        Notifier.post(context, "Soft reboot finished",
                "Tap to verify the desktop setup.", Notifier.ACTION_VERIFY);
    }
}
