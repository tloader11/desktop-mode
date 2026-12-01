// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BulletSpan;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {

    private enum Mode { CHECK, PREPARE, VERIFY }

    /** Look of the status card at the top. */
    private enum Tone {
        NEUTRAL(R.drawable.ic_info, R.color.on_primary_container, R.color.primary_container),
        BUSY(0, R.color.primary, R.color.primary_container),
        OK(R.drawable.ic_check_circle, R.color.ok, R.color.ok_container),
        WARN(R.drawable.ic_error, R.color.warn, R.color.warn_container),
        REBOOT(R.drawable.ic_restart, R.color.reboot, R.color.reboot_container),
        FAIL(R.drawable.ic_cancel, R.color.fail, R.color.fail_container);

        final int icon;
        final int color;
        final int container;

        Tone(int icon, int color, int container) {
            this.icon = icon;
            this.color = color;
            this.container = container;
        }
    }

    // Static so a running job is not duplicated if the activity is recreated.
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    /** Battery card readings: own thread, so they never wait behind a long check. */
    private static final ExecutorService BATTERY_IO = Executors.newSingleThreadExecutor();
    private static final long BATTERY_REFRESH_MS = 3000;
    private static final AtomicBoolean BUSY = new AtomicBoolean();

    private static final int COUNTDOWN_SECONDS = 10;
    private static final int MAX_LOG_CHARS = 60_000; // keep the log view's layout cheap

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final RootShell.Logger logger = line -> {
        android.util.Log.i("DesktopModus", line); // also in logcat: adb logcat -s DesktopModus
        ui.post(() -> appendLog(line));
    };
    private final Runnable countdownTick = this::countdownTick;

    private ScrollView page;
    // status card
    private View statusBadge;
    private ImageView statusIcon;
    private ProgressBar statusSpinner;
    private TextView statusTitle;
    private TextView statusText;
    private TextView displayChip;
    private TextView lastChip;
    private TextView rebootNote;
    private Button checkButton;
    private Button prepareButton;
    // countdown
    private View countdownCard;
    private TextView countdownTitle;
    private TextView countdownText;
    private ProgressBar countdownProgress;
    // Linux environments
    /** "Prepare" while the Terminal is not ready, then "Start VM" / "Restart VM". */
    private Button vmButton;
    private Button vmStopButton;
    private TextView terminalStatusChip;
    private TextView vmText;
    private TextView vmHealth;
    // battery card
    private TextView batterySubtitle;
    private TextView batteryStatus;
    private TextView batteryText;
    private TextView batteryWarning;
    private final Runnable batteryTick = this::refreshBattery;
    // monitor card
    private View monitorCard;
    private TextView monitorName;
    private TextView monitorSubtitle;
    private TextView monitorMode;
    private TextView monitorText;
    private Switch monitorFullscreen;
    private Button monitorChoose;
    private Button monitorBest;
    private Monitor.Info monitor;
    /** Mode just requested, to tell whether the monitor switched (some need a replug). */
    private Monitor.Mode requestedMode;
    private LinuxSession.State lastState;
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
            refreshEnvironments();
        }

        @Override
        public void onDisplayRemoved(int displayId) {
            refreshEnvironments();
        }

        @Override
        public void onDisplayChanged(int displayId) {
            if (monitor != null && displayId == monitor.displayId) refreshEnvironments();
        }
    };
    private TextView chrootText;
    private Switch chrootGpu;
    private View chrootGpuText;
    private TextView chrootStatusChip;
    private Button chrootStartButton;
    private Button chrootStopButton;
    // checklist / log
    private View tabs;
    private TextView checklistTab;
    private TextView logTab;
    private View checklistCard;
    private ChecklistView checklist;
    private View checklistEmpty;
    private View logCard;
    private ScrollView logScroll;
    private TextView logView;

    /** The top card covers what both Linux options need on an external screen. */
    private static final Set<Checks.Group> TOP = EnumSet.of(Checks.Group.DESKTOP);
    private static final Set<Checks.Group> TERMINAL = EnumSet.of(Checks.Group.TERMINAL);

    private boolean buttonsEnabled = true;
    /** Terminal items not OK; -1 = not known yet. */
    private int terminalNotOk = -1;
    private boolean vmRunning;
    private boolean chrootActive = true;
    /** False while a card's state is still being checked: its main button is then disabled. */
    private boolean terminalKnown;
    private boolean chrootKnown;
    /** Last Chroot.status() result; null = not known yet. */
    private String chrootState;
    /** Desktop-mode items not OK (from the last run covering them); -1 = not known yet. */
    private int desktopNotOk = -1;

    private int countdownLeft = -1;
    /** A shortcut action that arrived while the app was busy; runs when the current job ends. */
    private String pendingAction;
    private int stepCount;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Settings.apply(this);
        setContentView(R.layout.activity_main);
        bindViews();
        extractAssets();
        State.resetIfNewKernelBoot(this);
        requestNotificationPermission();
        // A restored screen skips the launch action, except one-tap actions from a shortcut or
        // the notification (start/stop): those must run even when Android restores the app.
        String action = getIntent() == null ? null : getIntent().getStringExtra(Notifier.EXTRA_ACTION);
        boolean oneTap = action != null && (action.startsWith("start_") || action.startsWith("confirm_stop_"));
        if (savedInstanceState == null || oneTap) handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Settings.apply(this);
        getSystemService(DisplayManager.class).registerDisplayListener(displayListener, ui);
        ui.removeCallbacks(batteryTick);
        refreshBattery();
        refreshEnvironments();
    }

    @Override
    protected void onPause() {
        getSystemService(DisplayManager.class).unregisterDisplayListener(displayListener);
        ui.removeCallbacks(batteryTick);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(countdownTick); // never soft-reboot from a countdown nobody can see
        super.onDestroy();
    }

    private void handleIntent(Intent intent) {
        String action = intent == null ? null : intent.getStringExtra(Notifier.EXTRA_ACTION);
        if (intent != null) intent.removeExtra(Notifier.EXTRA_ACTION);

        if ("start_chroot".equals(action) || "start_vm".equals(action)) {   // launcher shortcut
            if (BUSY.get() || countdownLeft >= 0) {
                pendingAction = action; // e.g. the check on opening is still running
                appendLog("Will " + (action.equals("start_vm") ? "start the Linux VM" : "start the Debian desktop")
                        + " when the current step is done.");
            } else {
                runAction(action);
            }
        } else if (LinuxNotification.ACTION_STOP_CHROOT.equals(action)) {
            confirmStopChroot();
        } else if (LinuxNotification.ACTION_STOP_VM.equals(action)) {
            confirmStopVm();
        } else if (Notifier.ACTION_PREPARE.equals(action)) {
            start(Mode.PREPARE, TOP);
        } else if (Notifier.ACTION_VERIFY.equals(action) || State.pendingVerify(this)) {
            start(Mode.VERIFY, TOP);
        } else if (action == null && Settings.autoCheck(this)) {
            start(Mode.CHECK, TOP);
        }
    }

    // --- running checks ------------------------------------------------------------------------

    /** @param scope what to check/prepare: everything (top card) or only the Linux Terminal */
    private void start(Mode mode, Set<Checks.Group> scope) {
        if (countdownLeft >= 0) return;
        if (!BUSY.compareAndSet(false, true)) {
            appendLog("Already running, please wait.");
            return;
        }
        setButtonsEnabled(false);
        rebootNote.setVisibility(View.GONE);
        setSteps(new ArrayList<>());
        boolean terminalOnly = !scope.contains(Checks.Group.DESKTOP);
        setStatus(Tone.BUSY, mode == Mode.CHECK ? (terminalOnly ? "Checking Linux Terminal…" : "Checking…")
                : mode == Mode.PREPARE ? (terminalOnly ? "Preparing Linux Terminal…" : "Preparing…")
                : "Verifying after soft reboot…", "Starting…");
        appendLog("\n===== " + mode + (terminalOnly ? " (Linux Terminal only) " : " ") + DateFormat.getDateTimeInstance().format(new Date()) + " =====");

        Context app = getApplicationContext();
        int attempts = State.attempts(app);
        if (attempts > 0) {
            appendLog("Soft reboots by this app since last success: " + attempts
                    + " (last: " + DateFormat.getDateTimeInstance().format(new Date(State.lastSoftReboot(app))) + ")");
        }

        WORKER.execute(() -> {
            Checks.Report report = null;
            try {
                int displays = Checks.externalDisplayCount(logger);
                ui.post(() -> showDisplay(displays));
                // Checks run several at a time (Checks.PARALLEL), so the status counts finished ones.
                report = new Checks(logger, mode == Mode.PREPARE, attempts, scope).run(new Checks.Progress() {
                    private volatile List<String> titles = new ArrayList<>();
                    private final java.util.concurrent.atomic.AtomicInteger finished =
                            new java.util.concurrent.atomic.AtomicInteger();

                    @Override
                    public void planned(List<String> t, List<String> sections) {
                        titles = t;
                        ui.post(() -> setSteps(t, sections));
                    }

                    @Override
                    public void running(int index) {
                        String title = index < titles.size() ? titles.get(index) : "";
                        int n = finished.get();
                        ui.post(() -> {
                            checklist.running(index);
                            statusText.setText(progressText(n, title));
                        });
                    }

                    @Override
                    public void done(int index, Checks.Item item) {
                        int n = finished.incrementAndGet();
                        ui.post(() -> {
                            showItem(index, item);
                            if (n < stepCount) statusText.setText(progressText(n, null));
                        });
                    }
                });
            } catch (RuntimeException e) {
                logger.log("ERROR: " + e);
            }
            Checks.Report result = report;
            ui.post(() -> {
                BUSY.set(false);
                ui.post(this::runPendingAction);
                setButtonsEnabled(true);
                checklist.closeOpen("Interrupted, see the log");
                onFinished(mode, result);
                refreshEnvironments();
            });
        });
    }

    private void onFinished(Mode mode, Checks.Report report) {
        Context app = getApplicationContext();
        boolean full = report == null || report.scope.contains(Checks.Group.DESKTOP);
        boolean rebootAhead = report != null && mode != Mode.PREPARE && report.needsSoftReboot();
        if (full) {
            prepareButton.setText(rebootAhead ? R.string.prepare_reboot : R.string.prepare);
            // Nothing to prepare: hide Prepare and let Check take the full width.
            int v = report != null && report.allOk() ? View.GONE : View.VISIBLE;
            prepareButton.setVisibility(v);
            findViewById(R.id.prepare_gap).setVisibility(v);
        }
        if (report != null) showGroupChips(report);
        lastChip.setText("Checked " + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date()));
        lastChip.setVisibility(View.VISIBLE);
        if (report == null) {
            setStatus(Tone.FAIL, "Something went wrong", "An internal error stopped the run. The log has the details.");
            if (mode == Mode.VERIFY) State.clearPending(app);
            return;
        }
        showSummary(report, rebootAhead);

        if (!report.rootOk) {
            if (mode == Mode.VERIFY) {
                State.clearPending(app);
                Notifier.post(app, "Desktop setup: no root",
                        "Grant root to Desktop Modus in the KernelSU manager, then tap Check.", null);
            }
            return;
        }

        if (report.allOk()) {
            if (full) State.markAllOk(app); // resets the soft-reboot counter: only for a full run
            appendLog("All checks OK. Desktop mode is ready.");
            if (mode == Mode.VERIFY) Notifier.post(app, "Desktop mode ready", "All checks passed.", null);
            return;
        }

        switch (mode) {
            case PREPARE:
                if (report.needsSoftReboot()) {
                    startCountdown(report.softRebootReasons());
                } else {
                    appendLog("No soft reboot needed, but some items are not OK; see the checklist.");
                }
                break;
            case VERIFY:
                State.clearPending(app);
                // No automatic fix/reboot loop here: the user decides by tapping.
                boolean retry = !report.hasFailures() && State.attempts(app) < State.MAX_SOFT_REBOOT_ATTEMPTS;
                if (retry) {
                    Notifier.post(app, "Desktop setup not finished",
                            report.problems() + "\nTap to run Prepare again.", Notifier.ACTION_PREPARE);
                } else {
                    Notifier.post(app, "Desktop setup failed", report.problems(), null);
                }
                break;
            case CHECK:
                appendLog("Tap Prepare to fix what can be fixed (soft reboots if needed).");
                break;
        }
    }

    private void showSummary(Checks.Report report, boolean rebootAhead) {
        int total = report.items.size();
        boolean terminalOnly = !report.scope.contains(Checks.Group.DESKTOP);
        if (report.allOk()) {
            setStatus(Tone.OK, terminalOnly ? "Linux Terminal ready" : "Desktop mode ready",
                    terminalOnly ? "All " + total + " Terminal checks passed."
                            : "All " + total + " checks passed. Both Linux options below can use the external screen.");
            return;
        }
        if (!report.rootOk) {
            setStatus(Tone.FAIL, "No root access",
                    "Grant root to this app in the KernelSU manager, then tap Check.");
            return;
        }
        int ok = 0, reboot = 0, fail = 0;
        for (Checks.Item i : report.items) {
            if (i.isOk()) ok++;
            else if (i.needsSoftReboot()) reboot++;
            else if (i.status == Checks.Status.FAIL) fail++;
        }
        int todo = total - ok - reboot - fail;
        String counts = ok + " of " + total + (terminalOnly ? " Terminal checks" : "") + " OK";
        if (fail > 0) {
            setStatus(Tone.FAIL, fail == 1 ? "1 check failed" : fail + " checks failed",
                    counts + ". Prepare can't fix failed items; open them below for details.");
        } else if (reboot > 0) {
            setStatus(Tone.REBOOT, "Soft reboot needed",
                    counts + ". Prepare fixes the rest and then soft-reboots the phone.");
        } else {
            setStatus(Tone.WARN, todo == 1 ? "1 item needs fixing" : todo + " items need fixing",
                    counts + ". Prepare can fix this without a soft reboot.");
        }
        if (rebootAhead) {
            rebootNote.setText("Prepare will soft-reboot the phone (10 s countdown, cancellable) for:\n"
                    + report.softRebootReasons().replace("- ", "•  "));
            rebootNote.setVisibility(View.VISIBLE);
        }
    }

    /** Status chip on the Linux Terminal card, from the last run that covered the Terminal. */
    private void showGroupChips(Checks.Report report) {
        int d = report.notOk(Checks.Group.DESKTOP);
        if (d >= 0) {
            desktopNotOk = d;
            showChrootState();
        }
        int n = report.notOk(Checks.Group.TERMINAL);
        if (n < 0) return;
        terminalNotOk = n;
        showTerminalState();
    }

    /** Terminal card: status chip, main button (Prepare / Start VM / Restart VM) and Stop. */
    private void showTerminalState() {
        terminalKnown = vmRunning || terminalNotOk >= 0;
        if (!terminalKnown) {
            showChecking(terminalStatusChip, vmText, vmButton);
            updateButtons();
            return;
        }
        ChecklistView.Kind kind;
        String label;
        if (vmRunning) {
            kind = ChecklistView.Kind.OK;
            label = "Running";
        } else if (terminalNotOk == 0) {
            kind = ChecklistView.Kind.OK;
            label = "Ready";
        } else if (terminalNotOk > 0) {
            kind = ChecklistView.Kind.TODO;
            label = terminalNotOk + " to fix";
        } else {
            kind = ChecklistView.Kind.SKIPPED;
            label = "…";
        }
        terminalStatusChip.setText(label);
        terminalStatusChip.setTextColor(getColor(kind.color));
        terminalStatusChip.setBackgroundTintList(ColorStateList.valueOf(getColor(kind.container)));
        terminalStatusChip.setVisibility(View.VISIBLE);

        boolean ready = terminalNotOk == 0;
        vmButton.setText(!ready ? R.string.prepare : vmRunning ? R.string.vm_restart : R.string.vm_start);
        if (!ready) vmText.setText(bulletList(R.string.vm_prepare_intro, R.array.vm_prepare_steps));
        else vmText.setText(vmRunning ? R.string.vm_running_text : R.string.vm_start_text);
        vmButton.setCompoundDrawablesRelativeWithIntrinsicBounds(ready ? R.drawable.ic_play : 0, 0, 0, 0);
        showVmHealth();
        updateButtons();
    }

    private void showItem(int index, Checks.Item item) {
        ChecklistView.Kind kind;
        String chip;
        switch (item.status) {
            case OK:
                kind = ChecklistView.Kind.OK;
                chip = null;
                break;
            case FIXED:
                kind = item.rebootRequired ? ChecklistView.Kind.REBOOT : ChecklistView.Kind.FIXED;
                chip = item.rebootRequired ? "Fixed · reboot" : "Fixed";
                break;
            case NEEDS_FIX_REBOOT:
                kind = ChecklistView.Kind.REBOOT;
                chip = "Fix + reboot";
                break;
            case NEEDS_SOFT_REBOOT:
                kind = ChecklistView.Kind.REBOOT;
                chip = "Soft reboot";
                break;
            case WAIT:
                kind = ChecklistView.Kind.WAIT;
                chip = "After reboot";
                break;
            case FAIL:
                kind = ChecklistView.Kind.FAIL;
                chip = "Failed";
                break;
            default:
                kind = ChecklistView.Kind.TODO;
                chip = "Needs fix";
                break;
        }
        checklist.done(index, kind, chip, item.detail, item.purpose);
    }

    // --- soft reboot countdown -----------------------------------------------------------------

    private void startCountdown(String reasons) {
        countdownLeft = COUNTDOWN_SECONDS;
        countdownText.setText("Needed for:\n" + reasons.replace("- ", "•  "));
        countdownProgress.setMax(COUNTDOWN_SECONDS);
        countdownCard.setVisibility(View.VISIBLE);
        page.post(() -> page.smoothScrollTo(0, Math.max(0, countdownCard.getTop() - dp(120))));
        setButtonsEnabled(false);
        appendLog("Soft reboot needed for:\n" + reasons);
        countdownTick();
    }

    private void countdownTick() {
        if (countdownLeft <= 0) {
            hideCountdown();
            doSoftReboot();
            return;
        }
        countdownTitle.setText("Soft reboot in " + countdownLeft + " s");
        countdownProgress.setProgress(countdownLeft, true);
        countdownLeft--;
        ui.postDelayed(countdownTick, 1000);
    }

    private void cancelCountdown() {
        ui.removeCallbacks(countdownTick);
        hideCountdown();
        setButtonsEnabled(true);
        appendLog("Soft reboot cancelled.");
    }

    private void hideCountdown() {
        countdownLeft = -1;
        countdownCard.setVisibility(View.GONE);
    }

    private void doSoftReboot() {
        if (!BUSY.compareAndSet(false, true)) return;
        Context app = getApplicationContext();
        State.markSoftReboot(app);
        setStatus(Tone.BUSY, "Soft rebooting…", "Reopen this app (or tap its notification) when the phone is back.");
        WORKER.execute(() -> {
            RootShell.Result r = RootShell.softReboot(logger);
            ui.post(() -> {
                BUSY.set(false);
                if (!r.ok()) {
                    State.unmarkSoftReboot(app);
                    setButtonsEnabled(true);
                    setStatus(Tone.FAIL, "Soft reboot failed", "It could not be issued (exit " + r.exitCode + "). See the log.");
                    appendLog("Soft reboot could not be issued (exit " + r.exitCode + ").");
                } else {
                    appendLog("Soft reboot issued; see /data/local/tmp/pdm_softreboot.log if nothing happens.");
                }
            });
        });
    }

    // --- UI ------------------------------------------------------------------------------------

    private void bindViews() {
        page = findViewById(R.id.page);
        // targetSdk 35+ is edge-to-edge: keep content out of the system bars.
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsets.CONSUMED;
        });

        statusBadge = findViewById(R.id.status_badge);
        statusIcon = findViewById(R.id.status_icon);
        statusSpinner = findViewById(R.id.status_spinner);
        statusTitle = findViewById(R.id.status_title);
        statusText = findViewById(R.id.status_text);
        displayChip = findViewById(R.id.chip_display);
        lastChip = findViewById(R.id.chip_last);
        rebootNote = findViewById(R.id.reboot_note);
        checkButton = findViewById(R.id.btn_check);
        prepareButton = findViewById(R.id.btn_prepare);
        checkButton.setOnClickListener(v -> start(Mode.CHECK, TOP));
        prepareButton.setOnClickListener(v -> start(Mode.PREPARE, TOP));

        countdownCard = findViewById(R.id.countdown_card);
        countdownTitle = findViewById(R.id.countdown_title);
        countdownText = findViewById(R.id.countdown_text);
        countdownProgress = findViewById(R.id.countdown_progress);
        findViewById(R.id.btn_cancel_reboot).setOnClickListener(v -> cancelCountdown());

        vmButton = findViewById(R.id.btn_vm);
        vmButton.setOnClickListener(v -> {
            if (terminalNotOk == 0) confirmStartVm();
            else start(Mode.PREPARE, TERMINAL);
        });
        vmStopButton = findViewById(R.id.btn_vm_stop);
        vmStopButton.setOnClickListener(v -> confirmStopVm());
        vmHealth = findViewById(R.id.vm_health);
        batterySubtitle = findViewById(R.id.battery_subtitle);
        batteryStatus = findViewById(R.id.battery_status);
        batteryText = findViewById(R.id.battery_text);
        batteryWarning = findViewById(R.id.battery_warning);
        monitorCard = findViewById(R.id.monitor_card);
        monitorName = findViewById(R.id.monitor_name);
        monitorSubtitle = findViewById(R.id.monitor_subtitle);
        monitorMode = findViewById(R.id.monitor_mode);
        monitorText = findViewById(R.id.monitor_text);
        monitorFullscreen = findViewById(R.id.monitor_fullscreen);
        monitorChoose = findViewById(R.id.btn_monitor_choose);
        monitorBest = findViewById(R.id.btn_monitor_best);
        monitorChoose.setOnClickListener(v -> chooseMonitorMode());
        monitorBest.setOnClickListener(v -> setMonitorMode(monitor == null ? null : monitor.best()));
        findViewById(R.id.btn_settings).setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        terminalStatusChip = findViewById(R.id.terminal_status);
        vmText = findViewById(R.id.vm_text);
        chrootText = findViewById(R.id.chroot_text);
        chrootGpu = findViewById(R.id.chroot_gpu);
        chrootGpuText = findViewById(R.id.chroot_gpu_text);
        vmText.setText(bulletList(R.string.vm_prepare_intro, R.array.vm_prepare_steps));
        chrootText.setText(R.string.chroot_start_text);
        chrootStatusChip = findViewById(R.id.chroot_status);
        chrootStartButton = findViewById(R.id.btn_chroot_start);
        chrootStopButton = findViewById(R.id.btn_chroot_stop);
        // The Debian desktop needs desktop mode: until that is prepared, this button prepares it.
        chrootStartButton.setOnClickListener(v -> {
            if (desktopNotOk == 0 || "running".equals(chrootState)) startChroot();
            else start(Mode.PREPARE, TOP);
        });
        chrootStopButton.setOnClickListener(v -> confirmStopChroot());

        tabs = findViewById(R.id.tabs);
        checklistTab = findViewById(R.id.tab_checklist);
        logTab = findViewById(R.id.tab_log);
        checklistTab.setOnClickListener(v -> showTab(false));
        logTab.setOnClickListener(v -> showTab(true));
        checklistCard = findViewById(R.id.checklist_card);
        checklist = findViewById(R.id.checklist);
        checklistEmpty = findViewById(R.id.checklist_empty);
        logCard = findViewById(R.id.log_card);
        logScroll = findViewById(R.id.log_scroll);
        logView = findViewById(R.id.log);
        findViewById(R.id.btn_copy_log).setOnClickListener(v -> copyLog());
        findViewById(R.id.btn_clear_log).setOnClickListener(v -> logView.setText(""));
        page.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitLogWindow());

        setStatus(Tone.NEUTRAL, getString(R.string.idle_title), getString(R.string.idle_text));
        showTab(false);
        showTerminalState(); // "Checking…" until the first background check is done
        showChrootState();
    }

    private void setStatus(Tone tone, String title, String text) {
        statusTitle.setText(title);
        statusText.setText(text);
        statusBadge.setBackgroundTintList(ColorStateList.valueOf(getColor(tone.container)));
        boolean busy = tone == Tone.BUSY;
        statusSpinner.setVisibility(busy ? View.VISIBLE : View.GONE);
        statusIcon.setVisibility(busy ? View.GONE : View.VISIBLE);
        if (!busy) {
            statusIcon.setImageResource(tone.icon);
            statusIcon.setImageTintList(ColorStateList.valueOf(getColor(tone.color)));
        }
    }

    private String stepText(int index, String title) {
        return "Step " + (index + 1) + " of " + stepCount + " · " + title;
    }

    /** For checks running in parallel: "3 of 19 done", plus the step that just started. */
    private String progressText(int finished, String started) {
        return finished + " of " + stepCount + " done" + (started == null || started.isEmpty() ? "" : " · " + started);
    }

    private void setSteps(List<String> titles) {
        setSteps(titles, null);
    }

    private void setSteps(List<String> titles, List<String> sections) {
        stepCount = titles.size();
        checklist.setSteps(titles, sections);
        checklistEmpty.setVisibility(titles.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void showTab(boolean log) {
        checklistTab.setSelected(!log);
        logTab.setSelected(log);
        checklistCard.setVisibility(log ? View.GONE : View.VISIBLE);
        logCard.setVisibility(log ? View.VISIBLE : View.GONE);
        if (log) {
            // after the window has been resized to fit the screen
            logScroll.postDelayed(() -> logScroll.scrollTo(0, logView.getHeight()), 120);
            page.post(() -> page.smoothScrollTo(0, tabs.getTop() - dp(8)));
        }
    }

    /** Log window = visible page height below the tabs, so it fills the screen once scrolled to. */
    private void fitLogWindow() {
        int h = page.getHeight() - page.getPaddingTop() - page.getPaddingBottom()
                - tabs.getHeight() - logScroll.getTop() - dp(36);
        if (h < dp(240)) return;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) logScroll.getLayoutParams();
        if (lp.height != h) {
            lp.height = h;
            logScroll.post(() -> logScroll.setLayoutParams(lp));
        }
    }

    private void showDisplay(int count) {
        displayChip.setText(count < 0 ? "Monitor: unknown" : count > 0 ? "Monitor connected" : "No monitor");
        int color = getColor(count > 0 ? R.color.on_secondary_container : R.color.on_surface_variant);
        displayChip.setTextColor(color);
        displayChip.setCompoundDrawableTintList(ColorStateList.valueOf(color));
        displayChip.setBackgroundTintList(ColorStateList.valueOf(
                getColor(count > 0 ? R.color.secondary_container : R.color.surface_high)));
    }

    private void appendLog(String line) {
        if (logView == null) return;
        if (logView.length() > MAX_LOG_CHARS) {
            CharSequence t = logView.getText();
            logView.setText(t.subSequence(t.length() - MAX_LOG_CHARS / 2, t.length()));
        }
        // follow new output, unless the user scrolled up to read something
        boolean atEnd = logScroll.getScrollY() + logScroll.getHeight() >= logView.getHeight() - dp(24);
        logView.append(line + "\n");
        if (atEnd) logScroll.post(() -> logScroll.scrollTo(0, logView.getHeight()));
    }

    private void copyLog() {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("Desktop Modus log", logView.getText()));
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Log copied", Toast.LENGTH_SHORT).show();
    }

    private void setButtonsEnabled(boolean enabled) {
        buttonsEnabled = enabled;
        updateButtons();
    }

    /** Stop buttons are greyed out while there is nothing running to stop. */
    private void updateButtons() {
        checkButton.setEnabled(buttonsEnabled);
        prepareButton.setEnabled(buttonsEnabled);
        vmButton.setEnabled(buttonsEnabled && terminalKnown);
        vmStopButton.setEnabled(buttonsEnabled && vmRunning);
        chrootStartButton.setEnabled(buttonsEnabled && chrootKnown);
        chrootStopButton.setEnabled(buttonsEnabled && chrootActive);
        monitorChoose.setEnabled(buttonsEnabled);
        monitorBest.setEnabled(buttonsEnabled);
        monitorFullscreen.setEnabled(buttonsEnabled);
        chrootGpu.setEnabled(buttonsEnabled);
    }

    // --- Debian chroot desktop -----------------------------------------------------------------

    /** Quietly (no log, no checklist) reads the state of both Linux options for their cards. */
    /**
     * Quietly (no log, no checklist) reads what the cards show: both Linux options (with the
     * VM's health), the Terminal's readiness, desktop mode if no visible check ran yet, and the
     * monitor. Also keeps the "Linux running" notification in sync.
     */
    private void refreshEnvironments() {
        if (BUSY.get()) return;
        RootShell.Logger quiet = line -> { };
        Checks.Progress none = new Checks.Progress() {
            @Override
            public void planned(List<String> titles, List<String> sections) {
            }

            @Override
            public void running(int index) {
            }

            @Override
            public void done(int index, Checks.Item item) {
            }
        };
        boolean needDesktop = desktopNotOk < 0;
        WORKER.execute(() -> {
            Battery.enforce(getApplicationContext(), quiet); // charge limit is lost at every reboot
            LinuxSession.State state = LinuxSession.read(quiet);
            int notOk;
            try {
                notOk = new Checks(quiet, false, 0, TERMINAL).run(none).notOk(Checks.Group.TERMINAL);
            } catch (RuntimeException e) {
                notOk = -1;
            }
            int desktop = -1;
            if (needDesktop) {
                try {
                    desktop = new Checks(quiet, false, 0, TOP).run(none).notOk(Checks.Group.DESKTOP);
                } catch (RuntimeException e) {
                    desktop = -1;
                }
            }
            Monitor.Info read = Monitor.read(quiet);
            if (Monitor.enforce(getApplicationContext(), read, quiet)) read = Monitor.read(quiet);
            Monitor.Info mon = read;
            int n = notOk, d = desktop;
            ui.post(() -> {
                lastState = state;
                if (d >= 0 && desktopNotOk < 0) desktopNotOk = d;
                showChrootStatus(state.chroot);
                terminalNotOk = n;
                vmRunning = state.vmRunning;
                showTerminalState();
                showMonitor(mon);
                LinuxNotification.update(getApplicationContext(), state);
            });
        });
    }

    private void showChrootStatus(String st) {
        chrootState = st;
        showChrootState();
    }

    /** Debian desktop card: status chip and Start / Prepare / Stop, from chroot + desktop-mode state. */
    private void showChrootState() {
        String st = chrootState;
        // Running / not installed don't depend on desktop mode; "stopped" needs the desktop check.
        chrootKnown = st != null && (desktopNotOk >= 0 || !st.equals("stopped"));
        if (!chrootKnown) {
            showChecking(chrootStatusChip, chrootText, chrootStartButton);
            updateButtons();
            return;
        }
        boolean desktopReady = desktopNotOk == 0;
        ChecklistView.Kind kind;
        String label;
        if (st.equals("running")) {
            kind = ChecklistView.Kind.OK;
            label = "Running";
        } else if (st.equals("stopped")) {
            kind = desktopReady ? ChecklistView.Kind.OK : ChecklistView.Kind.TODO;
            label = desktopReady ? "Ready" : desktopNotOk < 0 ? "…" : "Not ready";
        } else if (st.startsWith("not installed")) {
            kind = ChecklistView.Kind.TODO;
            label = "Not installed";
        } else if (st.startsWith("partly")) {
            kind = ChecklistView.Kind.TODO;
            label = "Partly running";
        } else {
            kind = ChecklistView.Kind.SKIPPED;
            label = "Unknown";
        }
        chrootStatusChip.setText(label);
        chrootStatusChip.setTextColor(getColor(kind.color));
        chrootStatusChip.setBackgroundTintList(ColorStateList.valueOf(getColor(kind.container)));
        chrootStatusChip.setContentDescription("Debian desktop: " + st);
        chrootActive = !st.equals("stopped") && !st.startsWith("not installed");
        showChrootGpu();
        boolean prepareFirst = !desktopReady && !st.equals("running");
        chrootStartButton.setText(prepareFirst ? R.string.prepare : R.string.chroot_start);
        if (st.startsWith("not installed")) chrootText.setText(R.string.chroot_missing_text);
        else if (st.equals("running")) chrootText.setText(R.string.chroot_running_text);
        else if (prepareFirst) chrootText.setText(bulletList(R.string.chroot_prepare_intro, R.array.chroot_prepare_steps));
        else chrootText.setText(R.string.chroot_start_text);
        chrootStartButton.setCompoundDrawablesRelativeWithIntrinsicBounds(prepareFirst ? 0 : R.drawable.ic_play, 0, 0, 0);
        updateButtons();
    }

    private void runAction(String action) {
        if ("start_vm".equals(action)) startVm();
        else if ("start_chroot".equals(action)) startChroot();
    }

    private void runPendingAction() {
        String a = pendingAction;
        pendingAction = null;
        if (a != null && countdownLeft < 0) runAction(a);
    }

    private void startChroot() {
        runStages("START CHROOT DESKTOP", "Starting Debian desktop…", Arrays.asList(
                new Stage("Debian chroot installed", () -> Chroot.checkInstalled(logger)),
                new Stage("Mount /proc, /sys, /dev, storage; DNS + time zone", () -> Chroot.mount(logger)),
                new Stage("Start X server (Termux:X11) and open its window", () -> Chroot.x11(logger)),
                new Stage("Launch KDE Plasma", () -> Chroot.plasma(logger)),
                new Stage("KDE Plasma desktop running", () -> Chroot.waitForPlasma(logger))),
                "Debian desktop running", "Open Termux:X11 if its window is not showing.",
                "Debian desktop did not start");
    }

    private void confirmStopChroot() {
        new AlertDialog.Builder(this)
                .setTitle("Stop Debian desktop?")
                .setMessage("Stops KDE Plasma and the X server of the Debian chroot (not the Linux Terminal VM). "
                        + "Unsaved work in Linux apps on that desktop is lost. Frees its RAM; Debian's files stay.")
                .setPositiveButton("Stop", (d, w) -> runStages("STOP CHROOT DESKTOP", "Stopping Debian desktop…",
                        Arrays.asList(
                                new Stage("Stop Plasma, Linux apps and the X server", () -> Chroot.stop(logger)),
                                new Stage("Everything stopped", () -> Chroot.verifyStopped(logger))),
                        "Debian desktop stopped", "Its RAM is free again.",
                        "Stopping did not fully work"))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private interface RootJob {
        RootShell.Result run();
    }

    private static final class Stage {
        final String title;
        final RootJob job;

        Stage(String title, RootJob job) {
            this.title = title;
            this.job = job;
        }
    }

    /** Runs root jobs one after another with a spinner/check per stage; stops at the first failure. */
    private void runStages(String logTitle, String busyTitle, List<Stage> stages,
                           String okTitle, String okText, String failTitle) {
        if (!BUSY.compareAndSet(false, true)) {
            appendLog("Already running, please wait.");
            return;
        }
        setButtonsEnabled(false);
        rebootNote.setVisibility(View.GONE);
        List<String> titles = new ArrayList<>();
        for (Stage st : stages) titles.add(st.title);
        setSteps(titles);
        setStatus(Tone.BUSY, busyTitle, stepText(0, titles.get(0)));
        appendLog("\n===== " + logTitle + " " + DateFormat.getDateTimeInstance().format(new Date()) + " =====");
        WORKER.execute(() -> {
            String failedAt = null;
            for (int i = 0; i < stages.size(); i++) {
                int idx = i;
                ui.post(() -> {
                    checklist.running(idx);
                    statusText.setText(stepText(idx, titles.get(idx)));
                });
                RootShell.Result r;
                try {
                    r = stages.get(i).job.run();
                } catch (RuntimeException e) {
                    logger.log("ERROR: " + e);
                    r = new RootShell.Result(-1, "", e.toString());
                }
                RootShell.Result res = r;
                String line = lastLine(res);
                if (res.ok()) {
                    ui.post(() -> checklist.done(idx, ChecklistView.Kind.OK, null, line, null));
                } else {
                    ui.post(() -> checklist.done(idx, ChecklistView.Kind.FAIL, "Failed · exit " + res.exitCode, line, null));
                    failedAt = titles.get(idx);
                    break;
                }
            }
            String failed = failedAt;
            ui.post(() -> {
                BUSY.set(false);
                ui.post(this::runPendingAction);
                setButtonsEnabled(true);
                checklist.closeOpen("Interrupted, see the log");
                if (failed == null) setStatus(Tone.OK, okTitle, okText);
                else setStatus(Tone.FAIL, failTitle, "Failed at: " + failed + ". Details in the checklist and the log.");
                refreshEnvironments();
            });
        });
    }

    /** Last non-empty output line (stdout, else stderr) as a one-line result for the checklist. */
    private static String lastLine(RootShell.Result r) {
        for (String text : new String[]{r.out, r.err}) {
            if (text == null) continue;
            String[] lines = text.trim().split("\n");
            String last = lines[lines.length - 1].trim();
            if (!last.isEmpty()) return last;
        }
        return null;
    }

    // --- Start Linux VM ------------------------------------------------------------------------

    private void confirmStartVm() {
        new AlertDialog.Builder(this)
                .setTitle("Start Linux VM?")
                .setMessage("This (re)starts the Linux Terminal's Debian VM in a memory-safe way:\n\n"
                        + "1. Closes the Linux Terminal app. A running VM is stopped; unsaved work in it is lost.\n"
                        + "2. Keeps ~300 MB of phone RAM free (vm.watermark_scale_factor = "
                        + Checks.watermarkScaleFactor + ").\n"
                        + "3. Turns on huge pages for the VM, frees cached RAM and compacts memory "
                        + "(gives the VM 2 MB huge pages, so the hypervisor doesn't run out of mappings).\n"
                        + "4. Opens the Linux Terminal again.\n\n"
                        + "Why: the VM (" + Checks.vmMemoryMib + " MB) needs all of its RAM pinned by Android. "
                        + "Debian's pretouch-ram service does that right at boot, while this step made sure "
                        + "enough RAM is free. Otherwise pinning can fail later and the VM crashes "
                        + "(\"unknown gh exit reason: 3\").")
                .setPositiveButton("Start", (d, w) -> startVm())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmStopVm() {
        new AlertDialog.Builder(this)
                .setTitle("Stop Linux VM?")
                .setMessage("Closes the Linux Terminal app, which shuts down its Debian VM. "
                        + "Unsaved work in the VM is lost. Frees its RAM; the VM's files stay.")
                .setPositiveButton("Stop", (d, w) -> runStages("STOP LINUX VM", "Stopping Linux VM…",
                        Arrays.asList(new Stage("Close Linux Terminal and wait for the VM to exit",
                                () -> Checks.vmStop(logger))),
                        "Linux VM stopped", "Its RAM is free again.",
                        "Linux VM did not stop"))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void startVm() {
        runStages("START LINUX VM", "Starting Linux VM…", Arrays.asList(
                new Stage("Close Linux Terminal, free and compact RAM", () -> Checks.vmFreeRam(logger)),
                new Stage("Start the Linux Terminal VM", () -> Checks.vmLaunch(logger)),
                new Stage("VM survives boot (15 s) with its RAM pinned", () -> Checks.vmSurvivesBoot(logger))),
                "Linux VM running", "It survived boot; its RAM should now be fully pinned (VmLck in the log).",
                "Linux VM did not start");
    }

    /** Copies bundled files (gup_retry.ko, debian-chroot.sh, termux-va, monitor-caption.apk) to the app's files dir, where root reads them. */
    private void extractAssets() {
        VectorConfig.cacheDir = getCacheDir();
        Checks.kmodSourcePath = extractAsset(Checks.KMOD_ASSET);
        Chroot.scriptSourcePath = extractAsset(Chroot.SCRIPT_ASSET);
        String[] tva = new String[Chroot.TVA_ASSETS.length];
        for (int i = 0; i < tva.length; i++) tva[i] = extractAssetIfBundled(Chroot.TVA_ASSETS[i]);
        Chroot.tvaSourcePaths = tva;
        String caption = extractAsset(MonitorPatches.CAPTION_ASSET);
        long version = 0;
        if (caption != null) {
            PackageInfo info = getPackageManager().getPackageArchiveInfo(caption, 0);
            if (info != null) version = info.getLongVersionCode();
        }
        MonitorPatches.captionApkPath = version > 0 ? caption : null;
        MonitorPatches.captionBundledVersion = version;
    }

    /** Like {@link #extractAsset}, but quietly returns null for an optional asset that isn't bundled. */
    private String extractAssetIfBundled(String name) {
        try {
            String[] list = getAssets().list("");
            if (list == null || !java.util.Arrays.asList(list).contains(name)) return null;
        } catch (IOException e) {
            return null;
        }
        return extractAsset(name);
    }

    private String extractAsset(String name) {
        File out = new File(getFilesDir(), name);
        try (InputStream in = getAssets().open(name);
             FileOutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            return out.getAbsolutePath();
        } catch (IOException e) {
            appendLog("Could not extract " + name + ": " + e);
            return null;
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    /** Terminal card: how much of the VM's RAM is locked in place (what keeps it from crashing). */
    private void showVmHealth() {
        String health = lastState == null ? null : LinuxSession.vmHealth(lastState);
        if (!vmRunning || health == null || health.isEmpty()) {
            vmHealth.setVisibility(View.GONE);
            return;
        }
        boolean full = LinuxSession.vmFullyPinned(lastState);
        StringBuilder t = new StringBuilder(health);
        if (!full) t.append("\nStill locking RAM (normal for the first ~15 s after start).");
        if (lastState.kmodRetries > 0) {
            t.append("\nKernel fix stepped in ").append(lastState.kmodRetries)
                    .append(lastState.kmodRetries == 1 ? " time" : " times").append(" so far.");
        }
        int color = getColor(full ? R.color.ok : R.color.warn);
        vmHealth.setText(t);
        vmHealth.setTextColor(color);
        vmHealth.setCompoundDrawablesRelativeWithIntrinsicBounds(full ? R.drawable.ic_check_circle : R.drawable.ic_schedule, 0, 0, 0);
        vmHealth.setCompoundDrawableTintList(ColorStateList.valueOf(color));
        vmHealth.setVisibility(View.VISIBLE);
    }

    // --- battery card ------------------------------------------------------------------------

    private void refreshBattery() {
        RootShell.Logger quiet = line -> { };
        BATTERY_IO.execute(() -> {
            Battery.Info info = Battery.read(quiet);
            ui.post(() -> {
                showBattery(info);
                if (!isFinishing()) ui.postDelayed(batteryTick, BATTERY_REFRESH_MS);
            });
        });
    }

    private void showBattery(Battery.Info b) {
        if (b.percent < 0) {
            setChip(batteryStatus, ChecklistView.Kind.SKIPPED, "Unknown");
            batterySubtitle.setText("Could not read the battery (root?)");
            batteryText.setText("");
            batteryWarning.setVisibility(View.GONE);
            return;
        }
        double inW = b.batteryWatts();
        boolean limitOn = b.limit > 0;
        boolean held = b.plugged() && limitOn && !b.limitAllowsCharging;
        ChecklistView.Kind kind;
        String chip;
        if (!b.plugged()) {
            kind = ChecklistView.Kind.SKIPPED;
            chip = "On battery";
        } else if (held) {
            kind = ChecklistView.Kind.FIXED;
            chip = "Held at " + b.limit + "%";
        } else if ("Full".equalsIgnoreCase(b.status)) {
            kind = ChecklistView.Kind.OK;
            chip = "Full";
        } else if (inW > 0.2) {
            kind = ChecklistView.Kind.OK;
            chip = String.format(java.util.Locale.US, "Charging %.1f W", inW);
        } else {
            kind = ChecklistView.Kind.SKIPPED;
            chip = "Plugged in";
        }
        setChip(batteryStatus, kind, chip);

        batterySubtitle.setText(b.plugged()
                ? b.chargerName() + (b.usb ? String.format(java.util.Locale.US, " · %.1f V", b.usbVoltageUv / 1e6) : "")
                : "Not plugged in");

        StringBuilder t = new StringBuilder();
        t.append(String.format(java.util.Locale.US, "%d%%  ·  %.1f °C  ·  %.2f V", b.percent, b.tempDeci / 10.0, b.voltageUv / 1e6));
        if (b.plugged()) {
            t.append(String.format(java.util.Locale.US, "\nInto the battery: %.1f W", Math.max(0, inW)));
            if (b.usb) {
                t.append(String.format(java.util.Locale.US, "\nFrom the charger: %.1f W (%.1f V × %.2f A)",
                        b.chargerWatts(), b.usbVoltageUv / 1e6, b.usbCurrentUa / 1e6));
            }
        } else {
            t.append(String.format(java.util.Locale.US, "\nUsing: %.1f W", Math.max(0, -inW)));
        }
        t.append(limitOn ? "\n" + b.limit + "% limit: on" + (held ? " (charging paused, the phone runs from the charger)" : "")
                : "\n80% limit: off (Settings)");
        batteryText.setText(t);

        if (b.slowCharger()) {
            batteryWarning.setText("Slow charger: plain 5 V USB without fast charging, so at most about 8 W. "
                    + "A USB-PD charger and cable charge several times faster.");
            batteryWarning.setVisibility(View.VISIBLE);
        } else {
            batteryWarning.setVisibility(View.GONE);
        }
    }

    private void setChip(TextView chip, ChecklistView.Kind kind, String text) {
        chip.setText(text);
        chip.setTextColor(getColor(kind.color));
        chip.setBackgroundTintList(ColorStateList.valueOf(getColor(kind.container)));
    }

    // --- monitor card ------------------------------------------------------------------------

    private void showMonitor(Monitor.Info info) {
        monitor = info;
        showDisplay(info == null ? 0 : 1);
        if (info == null) {
            monitorCard.setVisibility(View.GONE);
            requestedMode = null;
            return;
        }
        monitorCard.setVisibility(View.VISIBLE);
        monitorName.setText(info.name);
        monitorSubtitle.setText(getString(R.string.monitor_subtitle) + " · display " + info.displayId);
        monitorMode.setText(info.current == null ? "Unknown mode" : info.current.label());
        Monitor.Mode best = info.best();
        Monitor.Mode saved = Monitor.Mode.fromKey(Settings.monitorMode(this, info.name));
        boolean onBest = best == null || best.sameAs(info.current);
        StringBuilder t = new StringBuilder();
        if (saved != null && saved.sameAs(info.current)) {
            t.append("Set by you").append(onBest ? " (its best mode)" : "").append(". Kept after unplugging and after a reboot.");
        } else if (onBest) {
            t.append("Using its best mode.");
        } else {
            t.append("Best mode: ").append(best.label()).append(". Now showing ")
                    .append(info.current == null ? "an unknown mode" : info.current.label()).append('.');
        }
        if (requestedMode != null && !requestedMode.sameAs(info.current)) {
            t.append(' ').append(getString(R.string.monitor_replug));
        } else if (requestedMode != null) {
            requestedMode = null;
        }
        monitorText.setText(t);
        monitorFullscreen.setOnCheckedChangeListener(null);
        monitorFullscreen.setChecked(info.fullscreen());
        monitorFullscreen.setOnCheckedChangeListener((v, on) -> setMonitorFullscreen(on));
        monitorBest.setVisibility(onBest ? View.GONE : View.VISIBLE);
        monitorChoose.setVisibility(info.canChoose ? View.VISIBLE : View.GONE);
    }

    private void chooseMonitorMode() {
        Monitor.Info info = monitor;
        if (info == null || info.modes.isEmpty()) return;
        boolean hasSaved = Settings.monitorMode(this, info.name) != null;
        int extra = hasSaved ? 1 : 0;
        String[] labels = new String[info.modes.size() + extra];
        if (hasSaved) labels[0] = "Let the phone choose";
        Monitor.Mode best = info.best();
        for (int i = 0; i < info.modes.size(); i++) {
            Monitor.Mode m = info.modes.get(i);
            labels[i + extra] = m.label() + (m.sameAs(info.current) ? "  (current)" : m.sameAs(best) ? "  (best)" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("Mode for " + info.name)
                .setItems(labels, (d, which) -> {
                    if (which < extra) resetMonitorMode();
                    else setMonitorMode(info.modes.get(which - extra));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void setMonitorMode(Monitor.Mode mode) {
        Monitor.Info info = monitor;
        if (info == null || mode == null) return;
        if (mode.sameAs(info.current)) {
            // Already showing it: just remember it. Re-plugging would knock windows off the monitor.
            Settings.setMonitorMode(this, info.name, mode.key());
            appendLog("Monitor mode " + mode.label() + " is already active; saved, so it is kept after a reboot.");
            showMonitor(info);
            return;
        }
        requestedMode = mode;
        Settings.setMonitorMode(this, info.name, mode.key());
        runStages("MONITOR MODE", "Switching the monitor…", Arrays.asList(
                new Stage("Set " + info.name + " to " + mode.label(), () -> Monitor.setMode(mode, logger))),
                "Monitor mode set", info.name + " now runs at " + mode.label() + ". The app keeps it after a reboot.",
                "Could not set the monitor mode");
    }

    /** Forgets the chosen mode and lets the phone pick again (all of the monitor's modes offered). */
    private void resetMonitorMode() {
        Monitor.Info info = monitor;
        if (info == null) return;
        requestedMode = null;
        Settings.setMonitorMode(this, info.name, null);
        runStages("MONITOR MODE", "Switching the monitor…", Arrays.asList(
                new Stage("Let the phone choose the mode for " + info.name, () -> Monitor.setMode(null, logger))),
                "Monitor mode reset", "The phone picks the mode for " + info.name + " again.",
                "Could not reset the monitor mode");
    }

    private void setMonitorFullscreen(boolean on) {
        Monitor.Info info = monitor;
        if (info == null) return;
        runStages("MONITOR WINDOWS", on ? "Making apps open fullscreen…" : "Allowing floating windows…", Arrays.asList(
                new Stage(on ? "Open apps fullscreen on the monitor" : "Allow floating windows on the monitor",
                        () -> Monitor.setFullscreen(info.displayId, on, logger))),
                on ? "Apps open fullscreen" : "Floating windows allowed",
                "Applies to apps you open on " + info.name + " from now on.",
                "Could not change the monitor's window mode");
    }

    /** GPU acceleration switch on the Debian card (only when the GPU driver is installed). */
    private void showChrootGpu() {
        String gpu = Chroot.gpuState;
        boolean available = !"unavailable".equals(gpu);
        chrootGpu.setVisibility(available ? View.VISIBLE : View.GONE);
        chrootGpuText.setVisibility(available ? View.VISIBLE : View.GONE);
        chrootGpu.setOnCheckedChangeListener(null);
        chrootGpu.setChecked("on".equals(gpu));
        chrootGpu.setOnCheckedChangeListener((v, on) -> setChrootGpu(on));
    }

    private void setChrootGpu(boolean on) {
        boolean running = "running".equals(chrootState);
        runStages("CHROOT GPU", on ? "Turning GPU acceleration on…" : "Turning GPU acceleration off…",
                Arrays.asList(new Stage(on ? "Use the GPU for the Debian desktop" : "Use the CPU for the Debian desktop",
                        () -> Chroot.gpu(on, logger))),
                on ? "GPU acceleration on" : "GPU acceleration off",
                running ? "Stop the Debian desktop and start it again to apply this."
                        : "Applies the next time you start the Debian desktop.",
                "Could not change GPU acceleration");
    }

    /** Neutral card state while its check is still running. */
    private void showChecking(TextView chip, TextView text, Button button) {
        chip.setText(R.string.checking);
        chip.setTextColor(getColor(R.color.on_surface_variant));
        chip.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.surface_high)));
        chip.setVisibility(View.VISIBLE);
        text.setText(R.string.checking_text);
        button.setText(R.string.checking);
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0);
    }

    /** "Intro:" followed by one bullet per array item. */
    private CharSequence bulletList(int introRes, int itemsRes) {
        SpannableStringBuilder sb = new SpannableStringBuilder(getString(introRes));
        for (String raw : getResources().getStringArray(itemsRes)) {
            String item = raw.replace("{size}", Settings.gb(Checks.vmMemoryMib));
            sb.append('\n');
            int start = sb.length();
            sb.append(item);
            sb.setSpan(new BulletSpan(dp(10), getColor(R.color.on_surface_variant), dp(2)),
                    start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
