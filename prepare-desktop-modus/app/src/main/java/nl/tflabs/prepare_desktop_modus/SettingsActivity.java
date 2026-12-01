// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Insets;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowInsets;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;

/** VM memory size, free-RAM reserve, charge limit, external display patches and auto check. */
public class SettingsActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        View page = findViewById(R.id.settings_page);
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsets.CONSUMED;
        });
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        long totalMb = totalRamMb();

        RadioGroup vm = findViewById(R.id.vm_options);
        int vmNow = Settings.vmMemoryMib(this);
        for (int mib : Settings.VM_MEMORY_OPTIONS) {
            String label = Settings.gb(mib);
            if (mib == Settings.DEFAULT_VM_MEMORY) label += " (recommended)";
            if (totalMb > 0 && mib > totalMb / 2) label += " (more than half the phone’s RAM)";
            addOption(vm, label, mib, mib == vmNow, () -> Settings.setVmMemoryMib(this, mib));
        }

        RadioGroup reserve = findViewById(R.id.reserve_options);
        int reserveNow = Settings.watermark(this);
        for (int factor : Settings.WATERMARK_OPTIONS) {
            // watermark_scale_factor is in units of 0.01 % of RAM
            String size = totalMb > 0 ? "About " + Math.round(totalMb * factor / 10000.0) + " MB" : factor / 100.0 + " % of RAM";
            String label = size + (factor == Settings.DEFAULT_WATERMARK ? " (recommended)" : factor < Settings.DEFAULT_WATERMARK ? " (more RAM for apps)" : " (safest for big VMs)");
            addOption(reserve, label, factor, factor == reserveNow, () -> Settings.setWatermark(this, factor));
        }

        // Charge limit: applied right away with root, on a background thread
        Switch charge = findViewById(R.id.charge_limit);
        charge.setChecked(Settings.chargeLimit(this));
        charge.setOnCheckedChangeListener((b, on) -> {
            Settings.setChargeLimit(this, on);
            charge.setEnabled(false);
            new Thread(() -> {
                RootShell.Result r = Battery.setLimit(on, line -> { });
                String now = r.out.trim();
                boolean ok = r.ok() && now.equals(on ? String.valueOf(Battery.LIMIT_PERCENT) : "0");
                runOnUiThread(() -> {
                    charge.setEnabled(true);
                    android.widget.Toast.makeText(this, ok
                            ? (on ? "Charging stops at 80%" : "Charging to 100% again")
                            : "Could not change the charge limit (root?)", android.widget.Toast.LENGTH_SHORT).show();
                });
            }).start();
        });

        setUpMonitorPatches();

        Switch auto = findViewById(R.id.auto_check);
        auto.setChecked(Settings.autoCheck(this));
        auto.setOnCheckedChangeListener((b, on) -> Settings.setAutoCheck(this, on));
    }

    // --- External display: restore stock / re-apply (MonitorPatches) -------------------------

    private void setUpMonitorPatches() {
        RadioGroup radius = findViewById(R.id.monitor_radius_options);
        int radiusNow = Settings.monitorCornerRadius(this);
        for (int px : Settings.MONITOR_RADIUS_OPTIONS) {
            String label = px < 0 ? "As HyperOS rounds them" : px == 0 ? "Square" : px + " px";
            if (px == Settings.DEFAULT_MONITOR_RADIUS) label += " (recommended)";
            // ids must be positive and unique; the radius itself can be -1
            addOption(radius, label, View.generateViewId(), px == radiusNow, () -> {
                Settings.setMonitorCornerRadius(this, px);
                new Thread(() -> {
                    boolean ok = MonitorPatches.applyCornerRadius(px, line -> { }).ok();
                    runOnUiThread(() -> android.widget.Toast.makeText(this, ok
                            ? "Monitor window corners: " + Checks.radiusLabel(px)
                            : "Could not set the corners (root?)", android.widget.Toast.LENGTH_SHORT).show());
                }).start();
            });
        }

        Button button = findViewById(R.id.btn_monitor_patches);
        showMonitorPatches();
        button.setOnClickListener(v -> {
            boolean restore = !Settings.stockMonitor(this);
            new AlertDialog.Builder(this)
                    .setTitle(restore ? "Restore stock external display?" : "Re-apply external display patches?")
                    .setMessage(restore
                            ? "This undoes everything added for the monitor:\n\n"
                            + "• resolution back to automatic\n"
                            + "• monitor window mode back to default\n"
                            + "• MIUI Home's monitor desktop back on (phone gestures break again while a monitor is connected)\n"
                            + "• Monitor Caption module off (Xiaomi's window controls and the status bar come back)\n\n"
                            + "System UI restarts at the end, so both screens flicker. Smart Dock stays disabled."
                            : "This switches MIUI Home's monitor desktop off, turns the Monitor Caption "
                            + "module on and makes the monitor open apps as windows. System UI restarts at the end.")
                    .setPositiveButton(restore ? "Restore stock" : "Re-apply", (d, w) -> runMonitorPatches(restore))
                    .setNegativeButton("Cancel", null)
                    .show();
        });
    }

    private void showMonitorPatches() {
        boolean stock = Settings.stockMonitor(this);
        ((TextView) findViewById(R.id.monitor_patch_text)).setText(stock ? R.string.settings_monitor_stock : R.string.settings_monitor_applied);
        Button button = findViewById(R.id.btn_monitor_patches);
        button.setText(stock ? R.string.settings_monitor_reapply : R.string.settings_monitor_restore);
        TextView status = findViewById(R.id.monitor_patch_status);
        new Thread(() -> {
            String text = String.join("\n", MonitorPatches.status(line -> { }));
            runOnUiThread(() -> status.setText(text));
        }).start();
    }

    private void runMonitorPatches(boolean restore) {
        Button button = findViewById(R.id.btn_monitor_patches);
        TextView result = findViewById(R.id.monitor_patch_result);
        button.setEnabled(false);
        result.setVisibility(View.VISIBLE);
        result.setText(restore ? "Restoring…" : "Re-applying…");
        StringBuilder lines = new StringBuilder();
        new Thread(() -> {
            MonitorPatches.Progress progress = line -> runOnUiThread(() -> {
                lines.append(lines.length() == 0 ? "" : "\n").append(line);
                result.setText(lines);
            });
            boolean ok = restore
                    ? MonitorPatches.restore(getApplicationContext(), line -> { }, progress)
                    : MonitorPatches.reapply(getApplicationContext(), line -> { }, progress);
            runOnUiThread(() -> {
                button.setEnabled(true);
                showMonitorPatches();
                android.widget.Toast.makeText(this, ok
                        ? (restore ? "External display restored to stock" : "External display patches applied")
                        : "Some steps failed (see the list)", android.widget.Toast.LENGTH_SHORT).show();
            });
        }).start();
    }

    private void addOption(RadioGroup group, String label, int id, boolean checked, Runnable onPick) {
        RadioButton b = new RadioButton(this);
        b.setId(View.generateViewId());
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTextColor(getColor(R.color.on_surface));
        b.setButtonTintList(getColorStateList(R.color.radio_tint));
        b.setMinHeight(Math.round(48 * getResources().getDisplayMetrics().density));
        b.setPadding(Math.round(8 * getResources().getDisplayMetrics().density), 0, 0, 0);
        group.addView(b);
        if (checked) group.check(b.getId());
        b.setOnCheckedChangeListener((v, isChecked) -> {
            if (isChecked) onPick.run();
        });
    }

    private static long totalRamMb() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/meminfo"))) {
            String first = r.readLine(); // MemTotal:  11325712 kB
            return Long.parseLong(first.replaceAll("[^0-9]", "")) / 1024;
        } catch (Exception e) {
            return -1;
        }
    }
}
