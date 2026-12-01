// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * The checklist. With {@code fix == false} it only reads state; with {@code fix == true}
 * ("Prepare") it also repairs what it can. All shell snippets go through {@link RootShell}.
 * After root access, the checks run {@link #PARALLEL} at a time (see {@link Step#lane}).
 */
final class Checks {

    enum Status {
        OK("OK"),
        FIXED("FIXED"),
        NEEDS_FIX("NEEDS FIX"),
        /** Check only: Prepare can fix it, but the fix needs a soft reboot to take effect. */
        NEEDS_FIX_REBOOT("NEEDS FIX (soft reboot needed)"),
        NEEDS_SOFT_REBOOT("NEEDS SOFT REBOOT"),
        WAIT("WILL CHECK AFTER SOFT REBOOT"),
        FAIL("FAIL");

        final String label;

        Status(String label) {
            this.label = label;
        }
    }

    static final class Item {
        final String name;
        final Status status;
        final String detail;
        /** A fix was applied that only takes effect after a soft reboot. */
        final boolean rebootRequired;
        /** Plain-language "what is this for", shown under the item. */
        final String purpose;

        Item(String name, Status status, String detail, boolean rebootRequired) {
            this(name, status, detail, rebootRequired, null);
        }

        Item(String name, Status status, String detail, boolean rebootRequired, String purpose) {
            this.name = name;
            this.status = status;
            this.detail = detail;
            this.rebootRequired = rebootRequired;
            this.purpose = purpose;
        }

        /** Same result under the checklist's title, with its explanation. */
        Item as(String title, String why) {
            return new Item(title, status, detail, rebootRequired, why);
        }

        boolean isOk() {
            return status == Status.OK || (status == Status.FIXED && !rebootRequired);
        }

        boolean needsSoftReboot() {
            return status == Status.NEEDS_SOFT_REBOOT || status == Status.NEEDS_FIX_REBOOT || rebootRequired;
        }

        String statusLabel() {
            return status == Status.FIXED && rebootRequired ? "FIXED, NEEDS SOFT REBOOT" : status.label;
        }
    }

    static final class Report {
        final boolean rootOk;
        final List<Item> items;
        /** Section of each item (same order as items). */
        final List<Group> groups;
        /** What this run covered. */
        final Set<Group> scope;

        Report(boolean rootOk, List<Item> items, List<Group> groups, Set<Group> scope) {
            this.rootOk = rootOk;
            this.items = Collections.unmodifiableList(items);
            this.groups = Collections.unmodifiableList(new ArrayList<>(groups));
            this.scope = scope;
        }

        /** Items of one section that are not OK; -1 if this run did not cover it. */
        int notOk(Group g) {
            if (!scope.contains(g)) return -1;
            if (!rootOk) return 1;
            int n = 0;
            for (int i = 0; i < items.size(); i++) if (groups.get(i) == g && !items.get(i).isOk()) n++;
            return n;
        }

        boolean allOk() {
            if (!rootOk) return false;
            for (Item i : items) if (!i.isOk()) return false;
            return true;
        }

        boolean needsSoftReboot() {
            for (Item i : items) if (i.needsSoftReboot()) return true;
            return false;
        }

        boolean hasFailures() {
            for (Item i : items) if (i.status == Status.FAIL) return true;
            return false;
        }

        /** One line per item that is not OK. */
        String problems() {
            StringBuilder sb = new StringBuilder();
            for (Item i : items) {
                if (i.isOk()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(i.name).append(": ").append(i.statusLabel());
            }
            return sb.toString();
        }

        String softRebootReasons() {
            StringBuilder sb = new StringBuilder();
            for (Item i : items) {
                if (!i.needsSoftReboot()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append("- ").append(i.name);
            }
            return sb.toString();
        }
    }

    // --- Device setup constants ---------------------------------------------------------------

    private static final String MODULES_DIR = "/data/adb/modules/";
    private static final String VECTOR_CLI = VectorConfig.CLI;
    private static final String ZYGISKD = MODULES_DIR + "zygisksu/bin/zygiskd";
    private static final String LSPD_LOG_GLOB = "/data/adb/lspd/log/modules_*.log";

    private static final String UPDATER_PKG = "com.android.updater";

    static final String HYPERDESKTOP_PKG = "io.github.the_marox.hyperdesktop";
    /** "system" is what loads the module into system_server; "android" alone does not. */
    private static final List<String> HYPERDESKTOP_SCOPE = Arrays.asList(
            "system/0", "android/0", "com.android.systemui/0", "com.android.settings/0");

    /**
     * MIUI Home's desktop for the monitor. It shares one process with the phone's home screen, and
     * Android gives that process the monitor's configuration while it is active, which breaks the
     * phone's back/home gestures (they are handled by MIUI Home). See NOTES.md.
     */
    private static final String MIUI_HOME_MONITOR = "com.miui.home/com.miui.home.launcher.SecondaryDisplayLauncher";

    private static final String KSUD = "/data/adb/ksud";
    /**
     * Lets the Linux Terminal VM's sound backend (crosvm_vu_snd) reach Android audio. HyperOS's
     * policy denies these, and the failed audio stream crashes the whole VM. Live-patched into the
     * kernel's policy: survives soft reboots, gone after a full reboot (like temp root itself).
     * Keep in sync with vm/vm-sound.sepolicy.rule in the parent project.
     */
    private static final List<String> VM_SOUND_RULES = Arrays.asList(
            "allow crosvm_vu_snd permission_service service_manager find",
            "allow crosvm_vu_snd audio_service service_manager find",
            "allow crosvm_vu_snd mediametrics_service service_manager find",
            "allow crosvm_vu_snd vendor_audio_prop file { read open getattr map }",
            "allow crosvm_vu_snd vendor_default_prop file { read open getattr map }",
            "allow crosvm_vu_fs vendor_default_prop file { read open getattr map }",
            "allow crosvm_vu_snd audioserver memfd_file { read write getattr map }",
            // Without these the sound backend gets far enough to abort() ("getNativeInterface\n            // failed"), which takes the whole VM down.
            "allow system_server crosvm_vu_snd binder { call transfer }",
            "allow crosvm_vu_snd system_server binder { call transfer }",
            "allow audioserver crosvm_vu_snd binder { call transfer }",
            "allow crosvm_vu_snd audioserver binder { call transfer }",
            "allow crosvm_vu_snd mediametrics binder { call transfer }",
            "allow crosvm_vu_snd batterystats_service service_manager find");
    /** tmpfs marker: present = rules applied since the last full reboot. Content = rules hash. */
    private static final String VM_SOUND_MARKER = "/dev/.pdm_vm_sound_rules";

    // --- Linux Terminal VM memory (see NOTES.md: pin_user_pages_fast -ENOMEM crash) ---
    static final String TERMINAL_PKG = "com.android.virtualization.terminal";
    private static final String TERMINAL_SETTINGS =
            "/data/data/" + TERMINAL_PKG + "/shared_prefs/terminal_settings.xml";
    /** 4 GB only works with huge pages (see checkThp / checkVmHugepages); without them use 3072. */
    /** From Settings (default 4096); read by the checks at run time. */
    static volatile int vmMemoryMib = 4096;
    private static final String VM_CONFIG = "/data/data/" + TERMINAL_PKG + "/files/linux/vm_config.json";
    private static final String THP = "/sys/kernel/mm/transparent_hugepage/";
    /** From Settings (default 300 = 3 % of RAM kept free); read by the checks at run time. */
    static volatile int watermarkScaleFactor = 300;
    /** From Settings: monitor patches restored to stock, so the monitor checks only report. */
    static volatile boolean stockMonitor;
    /** From Settings: window corner radius on the monitor (px, -1 = HyperOS's own). */
    static volatile int monitorCornerRadius = 4;

    // --- gup_retry.ko (kmod/ in the parent project) ---
    static final String KMOD_NAME = "gup_retry";
    static final String KMOD_ASSET = "gup_retry.ko";
    private static final String KMOD_DEST = "/data/adb/pdm/gup_retry.ko";
    /** The module only matches this exact GKI build (vermagic + symbol CRCs). */
    private static final String KMOD_KERNEL = "6.18.21-android17-5-g73d8f0bd19e0-ab16191870-4k";
    /** Set by MainActivity: where the bundled .ko was extracted (app files dir). */
    static volatile String kmodSourcePath;

    private static final Pattern ZYGOTE_OK =Pattern.compile("zygote_states:\\s*1\\b");
    private static final Pattern INJECT_OK = Pattern.compile("inject_state:\\s*1\\b");
    private static final Pattern MODULES64_VECTOR = Pattern.compile("modules64:[^\\n]*zygisk_vector");

    // -------------------------------------------------------------------------------------------

    /** The two things this app prepares. Root access is checked first in every run. */
    enum Group {
        DESKTOP("Desktop mode & HyperDesktop"),
        TERMINAL("Linux Terminal VM");

        final String title;

        Group(String title) {
            this.title = title;
        }
    }

    static final Set<Group> ALL = Collections.unmodifiableSet(EnumSet.allOf(Group.class));

    /** How many checks run at the same time (each is one or more short su calls). */
    static final int PARALLEL = 5;
    private static final ExecutorService POOL = Executors.newFixedThreadPool(PARALLEL, r -> {
        Thread t = new Thread(r, "checks");
        t.setDaemon(true);
        return t;
    });

    /** The caller's log; checks write through {@link #log}, which buffers per step. */
    private final RootShell.Logger out;
    /** Lines of the step running on this thread, written to {@link #out} in one piece when it ends. */
    private final ThreadLocal<List<String>> stepLines = new ThreadLocal<>();
    private final RootShell.Logger log;
    private final boolean fix;
    private final int softRebootAttempts;
    private final Set<Group> scope;

    Checks(RootShell.Logger log, boolean fix, int softRebootAttempts, Set<Group> scope) {
        this.out = log;
        this.log = line -> {
            List<String> b = stepLines.get();
            if (b != null) b.add(line);
            else out.log(line);
        };
        this.fix = fix;
        this.softRebootAttempts = softRebootAttempts;
        this.scope = scope;
    }

    /** Live progress of {@link #run}, called on the worker thread. */
    interface Progress {
        /** @param sections section title per step (same order as titles) */
        void planned(List<String> titles, List<String> sections);

        void running(int index);

        void done(int index, Item item);
    }

    private interface CheckFn {
        Item get();
    }

    private static final class Step {
        /** null = always runs (root access) */
        final Group group;
        final String title;
        final String why;
        final CheckFn check;
        /**
         * Steps in the same lane run one after another, in list order (they change the same thing
         * or read what an earlier one found); null = no constraint.
         */
        String lane;
        /** Also waits for the steps listed so far in these lanes. */
        String[] after = {};
        /**
         * Starts together with root access instead of after it (the slowest checks; without root or
         * its daemon it just fails fast). Must be the first step of its lane, with no {@link #after}.
         */
        boolean early;

        Step(Group group, String title, String why, CheckFn check) {
            this.group = group;
            this.title = title;
            this.why = why;
            this.check = check;
        }

        Step lane(String lane, String... after) {
            this.lane = lane;
            this.after = after;
            return this;
        }

        Step early() {
            this.early = true;
            return this;
        }
    }

    // Lanes. VECTOR: Prepare changes one Vector config (HyperDesktop, Monitor Caption), and
    // "HyperDesktop active" reads its result. TERMINAL_APP: both close the Linux Terminal and rewrite its files.
    private static final String VECTOR = "vector";
    private static final String ZYGISK = "zygisk";
    private static final String TERMINAL_APP = "terminal-app";

    private volatile Item vectorItem;
    private volatile Item zygiskItem;

    private List<Step> steps() {
        final Group D = Group.DESKTOP;
        final Group T = Group.TERMINAL;
        return Arrays.asList(
                new Step(null, "Root access", "Everything below needs root (KernelSU).", this::checkRoot),

                // --- Desktop mode & HyperDesktop ---
                new Step(D, "Zygisk Next module",
                        "Module zygisksu. Loads Xposed-style modules into apps; needed for Vector.",
                        () -> checkModule("zygisksu", "Zygisk Next")),
                new Step(D, "Vector module",
                        "Module zygisk_vector. The hooking framework that runs HyperDesktop Unlock.",
                        () -> checkModule("zygisk_vector", "Vector")),
                new Step(D, "System updates blocked",
                        "Suspends com.android.updater. Keeps HyperOS from updating, which could patch the temporary-root exploit.",
                        this::checkUpdater),
                new Step(D, "Freeform windows off",
                        "Global setting enable_freeform_support = 0. Off = apps open fullscreen on the monitor instead of as floating windows.",
                        () -> checkGlobalSetting("enable_freeform_support", "0", true)),
                new Step(D, "Forced resizing off",
                        "Global setting force_resizable_activities = 0. Off = apps are not forced into resizable floating windows.",
                        () -> checkGlobalSetting("force_resizable_activities", "0", true)),
                new Step(D, "Desktop on the monitor",
                        "Global setting force_desktop_mode_on_external_displays = 1. On = the monitor runs as a separate desktop instead of mirroring the phone.",
                        () -> checkGlobalSetting("force_desktop_mode_on_external_displays", "1", false)),
                new Step(D, "HyperDesktop enabled in Vector",
                        "HyperDesktop must hook the system (incl. 'system' = System Framework) to unlock the desktop.",
                        () -> vectorItem = checkVector()).lane(VECTOR).early(), // the slowest check (~1.7 s)
                new Step(D, "Phone gestures with the monitor",
                        "Turns off MIUI Home's own desktop on the monitor. It runs in the same app as the phone's home screen and "
                                + "makes the phone's back and home gestures use the monitor's size. The monitor shows Termux:X11 instead.",
                        this::checkMiuiHomeMonitor),
                new Step(D, "Monitor Caption module",
                        "Stock title bars on the monitor (move, maximize, close), no status bar there, small window corners "
                                + "(Settings), and a fix for HyperOS's display-mode loop that makes the phone hot. Needs Vector "
                                + "scope System UI and System Framework. Installs or updates the module bundled in this app "
                                + "(Alt+Tab and Win keys to Debian too); new module code is active after a soft reboot.",
                        // Only Prepare writes the Vector config; a check just reads it.
                        this::checkMonitorCaption).lane(fix ? VECTOR : null),
                new Step(D, "HyperDesktop shortcuts off",
                        "HyperDesktop's \"Desktop keyboard shortcuts\" (its Alt+Tab switcher, Alt+F4, Win+D, Win+1…9, "
                                + "Win+P, Print Screen) take those keys on the monitor before Debian gets them. Off = they go "
                                + "to the X11 session. Skipped when HyperDesktop isn't installed.",
                        this::checkHyperDesktopShortcuts),
                new Step(D, "Zygisk injected",
                        "Zygisk must be inside zygote for Vector to load; right after re-root this needs a soft reboot.",
                        () -> zygiskItem = checkZygisk()).lane(ZYGISK),
                new Step(D, "HyperDesktop active",
                        "Checked in system_server's module log. Confirms HyperDesktop's hooks are live (mirroring guard, desktop flags).",
                        () -> checkHyperDesktop(zygiskItem, vectorItem)).lane(VECTOR, ZYGISK),

                // --- Linux Terminal VM ---
                new Step(T, "VM sound rules",
                        "Lets the Linux Terminal VM's virtual sound card reach Android audio (HyperOS blocks it).",
                        this::checkVmSoundRules),
                new Step(T, "Free-RAM reserve",
                        "vm.watermark_scale_factor >= " + watermarkScaleFactor + ". Linux VM crash fix: Android keeps extra RAM truly free (set in Settings), so every page of the VM "
                                + "can be pinned. Too little free RAM makes pinning fail and kills the VM "
                                + "('unknown gh exit reason: 3'). Resets at a full reboot.",
                        this::checkWatermark),
                new Step(T, "Kernel module " + KMOD_NAME,
                        "Linux VM crash fix (kernel side): when pinning a VM page fails because the page is "
                                + "briefly busy, Android's kernel gives up and the VM dies. This module makes it "
                                + "retry instead. Gone after a full reboot; survives soft reboots.",
                        this::checkKernelModule),
                new Step(T, "Huge pages for VM RAM",
                        "Linux VM crash fix (hypervisor side): lets the VM's RAM use 2 MB huge pages, so the "
                                + "hypervisor needs ~512x fewer mappings. Without this, Gunyah runs out of its own "
                                + "memory above ~3 GB of VM RAM. Resets at a full reboot.",
                        this::checkThp),
                new Step(T, "VM huge pages setting",
                        "vm_config.json: \"hugepages\": true. Tells the Linux Terminal to request huge pages for the VM's RAM.",
                        this::checkVmHugepages).lane(TERMINAL_APP),
                new Step(T, "VM memory (" + vmMemoryMib + " MB)",
                        "Linux VM size. Works together with 'Start VM', which frees RAM first, and "
                                + "Debian's pretouch-ram service, which pins all VM memory at boot.",
                        this::checkVmMemory).lane(TERMINAL_APP));
    }

    Report run(Progress progress) {
        List<Step> steps = new ArrayList<>();
        for (Step s : steps()) if (s.group == null || scope.contains(s.group)) steps.add(s);
        // Root access is shown at the top of the first section of this run.
        Group first = scope.contains(Group.DESKTOP) ? Group.DESKTOP : Group.TERMINAL;
        List<String> titles = new ArrayList<>();
        List<String> sections = new ArrayList<>();
        List<Group> groups = new ArrayList<>();
        for (Step s : steps) {
            titles.add(s.title);
            groups.add(s.group == null ? first : s.group);
            sections.add((s.group == null ? first : s.group).title);
        }
        progress.planned(titles, sections);

        // Root access first: without it nothing else can run. Only the early steps start alongside it.
        Map<String, CompletableFuture<Item>> laneTail = new HashMap<>();
        Map<Integer, CompletableFuture<Item>> early = new HashMap<>();
        for (int i = 1; i < steps.size(); i++) {
            Step s = steps.get(i);
            if (!s.early) continue;
            int index = i;
            CompletableFuture<Item> f = CompletableFuture.supplyAsync(() -> runStep(s, index, progress), POOL);
            early.put(i, f);
            if (s.lane != null) laneTail.put(s.lane, f);
        }
        Item root = runStep(steps.get(0), 0, progress);
        if (root.status != Status.OK) {
            for (CompletableFuture<Item> f : early.values()) f.join(); // fails fast without root; let it finish
            return new Report(false, Collections.singletonList(root), groups.subList(0, 1), scope);
        }

        // The rest PARALLEL at a time; a step starts once the earlier steps of its lane(s) are done.
        List<CompletableFuture<Item>> futures = new ArrayList<>();
        for (int i = 1; i < steps.size(); i++) {
            Step s = steps.get(i);
            int index = i;
            if (early.containsKey(i)) {
                futures.add(early.get(i));
                continue;
            }
            List<CompletableFuture<Item>> deps = new ArrayList<>();
            if (s.lane != null && laneTail.containsKey(s.lane)) deps.add(laneTail.get(s.lane));
            for (String a : s.after) if (laneTail.containsKey(a)) deps.add(laneTail.get(a));
            CompletableFuture<Item> f = deps.isEmpty()
                    ? CompletableFuture.supplyAsync(() -> runStep(s, index, progress), POOL)
                    : CompletableFuture.allOf(deps.toArray(new CompletableFuture[0]))
                            .thenApplyAsync(v -> runStep(s, index, progress), POOL);
            if (s.lane != null) laneTail.put(s.lane, f);
            futures.add(f);
        }

        List<Item> items = new ArrayList<>();
        items.add(root);
        for (CompletableFuture<Item> f : futures) items.add(f.join());
        return new Report(true, items, groups, scope);
    }

    /** Runs one step on this thread; its log lines are written in one block when it ends. */
    private Item runStep(Step s, int index, Progress progress) {
        progress.running(index);
        long t0 = System.currentTimeMillis();
        List<String> lines = new ArrayList<>();
        stepLines.set(lines);
        Item item;
        try {
            item = s.check.get().as(s.title, s.why);
        } catch (RuntimeException e) {
            log.log("ERROR: " + e);
            item = new Item(s.title, Status.FAIL, e.toString(), false, s.why);
        } finally {
            stepLines.remove();
        }
        StringBuilder block = new StringBuilder("--- ").append(s.title)
                .append(String.format(java.util.Locale.ROOT, " (%.1f s)", (System.currentTimeMillis() - t0) / 1000.0));
        for (String l : lines) block.append('\n').append(l);
        out.log(block.toString());
        progress.done(index, item);
        return item;
    }

    /** Informational: number of external displays, or -1 if unknown. */
    static int externalDisplayCount(RootShell.Logger log) {
        RootShell.Result r = RootShell.run("dumpsys display | grep -c 'type=EXTERNAL'", log);
        try {
            return Integer.parseInt(r.out.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // --- 1. Root -------------------------------------------------------------------------------

    private Item checkRoot() {
        String name = "Root access";
        RootShell.Result r = sh("id");
        if (r.out.contains("uid=0")) return ok(name, firstLine(r.out));
        return new Item(name, Status.FAIL,
                "su failed (exit " + r.exitCode + "). Open the KernelSU manager, Superuser tab, and allow "
                        + "root for \"Desktop Modus\". Is temporary root active?", false);
    }

    // --- 2. KSU modules ------------------------------------------------------------------------

    private Item checkModule(String id, String label) {
        String name = "Module " + label + " (" + id + ")";
        String dir = MODULES_DIR + id;
        RootShell.Result r = sh("d=" + dir + "\n"
                + "if [ -d \"$d\" ]; then echo present; for f in disable remove; do [ -e \"$d/$f\" ] && echo \"flag:$f\"; done; "
                + "else echo missing; fi; true");
        if (!r.out.contains("present")) {
            return new Item(name, Status.FAIL, dir + " missing; install it via the KernelSU manager", false);
        }
        List<String> flags = new ArrayList<>();
        for (String line : lines(r.out)) if (line.startsWith("flag:")) flags.add(line.substring(5));
        if (flags.isEmpty()) return ok(name, "present and enabled");

        String found = "'" + String.join("' + '", flags) + "' file present";
        if (!fix) return new Item(name, Status.NEEDS_FIX_REBOOT, found + "; Prepare removes it", false);
        RootShell.Result rm = sh("rm -f " + dir + "/disable " + dir + "/remove");
        if (!rm.ok()) return new Item(name, Status.FAIL, found + "; could not remove it", false);
        return new Item(name, Status.FIXED, "removed " + String.join(", ", flags), true);
    }

    // --- 3. Updater ----------------------------------------------------------------------------

    private Item checkUpdater() {
        String name = "OTA updater frozen (" + UPDATER_PKG + ")";
        String state = updaterSuspendState();
        if ("suspended=true".equals(state)) return ok(name, state);
        if (state.isEmpty() && sh("pm path " + UPDATER_PKG).out.trim().isEmpty()) {
            return ok(name, "package not installed");
        }
        if (!fix) return new Item(name, Status.NEEDS_FIX, "state: " + orUnknown(state), false);

        // pm disable-user is refused on HyperOS ("miui core package"); suspend works.
        sh("pm suspend --user 0 " + UPDATER_PKG);
        sh("am force-stop " + UPDATER_PKG);
        String after = updaterSuspendState();
        if ("suspended=true".equals(after)) return new Item(name, Status.FIXED, "suspended and force-stopped", false);
        return new Item(name, Status.FAIL, "pm suspend did not stick (state: " + orUnknown(after) + ")", false);
    }

    private String updaterSuspendState() {
        return sh("dumpsys package " + UPDATER_PKG + " | grep -o 'suspended=[a-z]*' | head -1").out.trim();
    }

    private Item checkMiuiHomeMonitor() {
        String name = "MIUI Home desktop on the monitor off";
        if (stockMonitor) return ok(name, "left as is: external display restored to stock (Settings)");
        String state = miuiHomeMonitorState();
        if (state.equals("off")) return ok(name, "SecondaryDisplayLauncher disabled");
        if (state.equals("absent")) return ok(name, "MIUI Home has no monitor desktop");
        if (!fix) return new Item(name, Status.NEEDS_FIX, "MIUI Home runs its desktop on the monitor", false);
        sh("pm disable --user 0 " + MIUI_HOME_MONITOR);
        if (miuiHomeMonitorState().equals("off")) {
            return new Item(name, Status.FIXED, "SecondaryDisplayLauncher disabled (undo: pm enable " + MIUI_HOME_MONITOR + ")", false);
        }
        return new Item(name, Status.FAIL, "pm disable did not stick", false);
    }

    private Item checkMonitorCaption() {
        String name = "Monitor Caption module enabled";
        if (stockMonitor) return ok(name, "left as is: external display restored to stock (Settings)");
        int radius = monitorCornerRadius;
        String installedNote = null;
        long bundled = MonitorPatches.captionBundledVersion;
        if (MonitorPatches.captionApkPath != null) {
            // Install or update the bundled module first; enabling and scope follow below.
            long have = MonitorPatches.captionInstalledVersion(log);
            if (have < bundled) {
                String what = have == 0 ? "not installed (bundled v" + bundled + ")" : "v" + have + " installed, bundled v" + bundled;
                if (!fix) return new Item(name, Status.NEEDS_FIX_REBOOT, what, false);
                RootShell.Result r = MonitorPatches.installCaption(log);
                long now = MonitorPatches.captionInstalledVersion(log);
                if (!r.ok() || now < bundled) {
                    return new Item(name, Status.FAIL, "installing the bundled module failed (exit " + r.exitCode + "): " + r.out.trim(), false);
                }
                installedNote = have == 0 ? "installed v" + now : "updated v" + have + " → v" + now;
            }
        }
        String state = captionState(radius, false);
        if (state.equals("absent")) return ok(name, "module not installed and none bundled (see monitor-caption/ in the project)");
        if (installedNote != null) {
            sh(MonitorPatches.captionSetupScript(radius));
            String after = captionState(radius, true);
            if (!after.equals("ok")) return new Item(name, Status.FAIL, installedNote + ", but still missing: " + after, false);
            return new Item(name, Status.FIXED, installedNote + ", enabled for System UI and System Framework; active after a soft reboot", true);
        }
        if (state.equals("ok")) return ok(name, "enabled for System UI and System Framework, corners " + radiusLabel(radius));
        boolean needsReboot = state.contains("disabled") || state.contains("scope");
        if (!fix) return new Item(name, needsReboot ? Status.NEEDS_FIX_REBOOT : Status.NEEDS_FIX, "missing: " + state, false);
        sh(MonitorPatches.captionSetupScript(radius));
        String after = captionState(radius, true);
        if (after.equals("ok")) {
            return new Item(name, Status.FIXED, "set up (was missing: " + state + ")" + (needsReboot ? "; active after a soft reboot" : ""), needsReboot);
        }
        return new Item(name, Status.FAIL, "still missing: " + after, false);
    }

    private Item checkHyperDesktopShortcuts() {
        String name = "HyperDesktop keyboard shortcuts off";
        if (stockMonitor) return ok(name, "left as is: external display restored to stock (Settings)");
        String state = sh(MonitorPatches.hdShortcutsStateScript()).out.trim();
        if (state.equals("absent")) return ok(name, "HyperDesktop not installed");
        if (state.equals("off")) return ok(name, "Alt+Tab, Alt+F4 and Win shortcuts go to Debian");
        if (state.equals("noprefs")) {
            return new Item(name, Status.FAIL, "HyperDesktop has no settings yet: open the HyperDesktop app once, then run again", false);
        }
        if (!fix) return new Item(name, Status.NEEDS_FIX, "on: HyperDesktop takes Alt+Tab, Alt+F4 and Win shortcuts on the monitor", false);
        sh(MonitorPatches.hdShortcutsSetScript(false));
        if (sh(MonitorPatches.hdShortcutsStateScript()).out.trim().equals("off")) {
            return new Item(name, Status.FIXED, "turned off (undo: \"Desktop keyboard shortcuts\" in the HyperDesktop app)", false);
        }
        return new Item(name, Status.FAIL, "the setting did not stick", false);
    }

    static String radiusLabel(int radius) {
        return radius < 0 ? "as HyperOS rounds them" : radius == 0 ? "square" : radius + " px";
    }

    /** "on", "off" (disabled) or "absent" (this MIUI Home has no such activity). */
    private String miuiHomeMonitorState() {
        // dumpsys package names the activity both when on (resolver table) and off (disabledComponents);
        // pm dump also does, but takes 1.3 s.
        String out = sh("dumpsys package com.miui.home 2>/dev/null | grep -q 'launcher.SecondaryDisplayLauncher' || { echo absent; exit; }\n"
                + "cmd package query-activities --brief --components --user 0 -a android.intent.action.MAIN "
                + "-c android.intent.category.SECONDARY_HOME | grep -q '^com.miui.home/' && echo on || echo off").out.trim();
        return out.isEmpty() ? "on" : out;
    }

    // --- 4. Window settings --------------------------------------------------------------------

    private Item checkGlobalSetting(String key, String expected, boolean rebootAfterChange) {
        String name = "global " + key + " = " + expected;
        String current = sh("settings get global " + key).out.trim();
        if (expected.equals(current)) return ok(name, null);
        if (!fix) return new Item(name, rebootAfterChange ? Status.NEEDS_FIX_REBOOT : Status.NEEDS_FIX, "is " + current, false);

        sh("settings put global " + key + " " + expected);
        String after = sh("settings get global " + key).out.trim();
        if (!expected.equals(after)) return new Item(name, Status.FAIL, "still " + after + " after put", false);
        return new Item(name, Status.FIXED, "was " + current, rebootAfterChange);
    }

    // --- 5. Vector config ----------------------------------------------------------------------

    private static final class VectorState {
        boolean listed;
        boolean enabled;
        final List<String> missingScope = new ArrayList<>(HYPERDESKTOP_SCOPE);

        boolean ok() {
            return enabled && missingScope.isEmpty();
        }

        String describe() {
            if (!listed) return "module not listed by Vector";
            List<String> parts = new ArrayList<>();
            parts.add(enabled ? "enabled" : "NOT enabled");
            parts.add(missingScope.isEmpty() ? "scope complete" : "scope missing " + String.join(" ", missingScope));
            return String.join(", ", parts);
        }
    }

    private Item checkVector() {
        String name = "Vector: HyperDesktop enabled + scope";
        VectorConfig config = vector(false);
        if (!config.cliPresent) return new Item(name, Status.FAIL, VECTOR_CLI + " not found", false);
        if (!config.daemonRunning) return new Item(name, Status.WAIT, "Vector daemon not running yet", false);
        if (config.error != null) return new Item(name, Status.FAIL, config.error, false);

        VectorState before = vectorState(config);
        if (before.ok()) return ok(name, "enabled; scope " + String.join(" ", HYPERDESKTOP_SCOPE));
        if (!fix) return new Item(name, Status.NEEDS_FIX_REBOOT, before.describe(), false);

        boolean commandsOk = true;
        if (!before.enabled) {
            commandsOk = sh(VECTOR_CLI + " modules enable " + HYPERDESKTOP_PKG).ok();
        }
        if (!before.missingScope.isEmpty()) {
            commandsOk &= sh(VECTOR_CLI + " scope set " + HYPERDESKTOP_PKG + " "
                    + String.join(" ", HYPERDESKTOP_SCOPE)).ok();
        }
        VectorState after = vectorState(vector(true));
        if (after.ok()) return new Item(name, Status.FIXED, "was: " + before.describe(), true);
        if (commandsOk) {
            return new Item(name, Status.FIXED, "CLI accepted the change, but re-read shows: "
                    + after.describe() + " (see log)", true);
        }
        return new Item(name, Status.FAIL, "fix failed: " + after.describe() + " (see log)", false);
    }

    private static VectorState vectorState(VectorConfig c) {
        VectorState s = new VectorState();
        s.listed = c.listed(HYPERDESKTOP_PKG);
        s.enabled = c.enabled(HYPERDESKTOP_PKG);
        s.missingScope.removeAll(c.scope(HYPERDESKTOP_PKG));
        return s;
    }

    private VectorConfig vectorConfig;

    /**
     * Vector's config, read once per run and shared by the checks that need it (one root call
     * instead of a slow CLI call per question); {@code fresh} re-reads it after a change.
     */
    private synchronized VectorConfig vector(boolean fresh) {
        if (fresh || vectorConfig == null) vectorConfig = VectorConfig.read(log);
        return vectorConfig;
    }

    /**
     * "absent", "ok", or what is missing: "disabled", "scope-systemui", "scope-system" (Vector)
     * and "radius" (the property differs from the setting).
     */
    private String captionState(int radius, boolean fresh) {
        String pkg = MonitorPatches.CAPTION_MODULE;
        String prop = sh("pm path " + pkg + " >/dev/null 2>&1 || { echo absent; exit 0; }\n"
                + "getprop " + MonitorPatches.RADIUS_PROP).out.trim();
        if (prop.equals("absent")) return "absent";
        VectorConfig v = vector(fresh);
        if (v.error != null) return "Vector config unreadable (" + v.error + ")";
        Set<String> sc = v.scope(pkg);
        List<String> missing = new ArrayList<>();
        if (!v.enabled(pkg)) missing.add("disabled");
        if (!sc.contains("com.android.systemui/0")) missing.add("scope-systemui");
        if (!sc.contains("system/0")) missing.add("scope-system");
        if (!prop.equals(String.valueOf(radius))) missing.add("radius");
        return missing.isEmpty() ? "ok" : String.join(" ", missing);
    }

    // --- 7. Linux Terminal VM sound SELinux rules -----------------------------------------------

    private Item checkVmSoundRules() {
        String name = "Linux VM sound SELinux rules";
        String hash = Integer.toHexString(String.join("\n", VM_SOUND_RULES).hashCode());
        String marker = sh("cat " + VM_SOUND_MARKER + " 2>/dev/null; true").out.trim();
        if (hash.equals(marker)) return ok(name, VM_SOUND_RULES.size() + " rules applied since last full reboot");
        if (!fix) {
            return new Item(name, Status.NEEDS_FIX,
                    marker.isEmpty() ? "not applied since last full reboot" : "older rule set applied", false);
        }

        StringBuilder script = new StringBuilder("R=/data/local/tmp/pdm_vm_sound.rule\ncat > \"$R\" <<'EOF'\n");
        for (String rule : VM_SOUND_RULES) script.append(rule).append('\n');
        script.append("EOF\n")
                .append(KSUD).append(" sepolicy apply \"$R\" || exit $?\n")
                .append("rm -f \"$R\"\n")
                .append("echo ").append(hash).append(" > ").append(VM_SOUND_MARKER);
        RootShell.Result r = sh(script.toString());
        if (!r.ok()) return new Item(name, Status.FAIL, "ksud sepolicy apply failed (exit " + r.exitCode + ", see log)", false);
        return new Item(name, Status.FIXED, VM_SOUND_RULES.size()
                + " rules applied; restart the Linux Terminal if its VM is running", false);
    }

    // --- 7b. Linux VM memory: free-RAM margin + VM size ---------------------------------------

    private Item checkWatermark() {
        String name = "vm.watermark_scale_factor >= " + watermarkScaleFactor;
        String cur = sh("cat /proc/sys/vm/watermark_scale_factor").out.trim();
        int v;
        try { v = Integer.parseInt(cur); } catch (NumberFormatException e) { v = -1; }
        if (v >= watermarkScaleFactor) return ok(name, "is " + v);
        if (!fix) return new Item(name, Status.NEEDS_FIX, "is " + cur + " (Android default)", false);
        sh("echo " + watermarkScaleFactor + " > /proc/sys/vm/watermark_scale_factor");
        String after = sh("cat /proc/sys/vm/watermark_scale_factor").out.trim();
        if (String.valueOf(watermarkScaleFactor).equals(after)) return new Item(name, Status.FIXED, "was " + cur, false);
        return new Item(name, Status.FAIL, "still " + after, false);
    }

    private Item checkVmMemory() {
        String name = "Linux VM memory = " + vmMemoryMib + " MB";
        String cur = vmMemorySetting();
        if (String.valueOf(vmMemoryMib).equals(cur)) return ok(name, null);
        if (cur.equals("nofile")) return new Item(name, Status.FAIL, "Linux Terminal not set up yet (open it once)", false);
        if (!fix) return new Item(name, Status.NEEDS_FIX, "is " + cur + " MB; Prepare closes the Terminal to change it", false);
        // The Terminal rewrites its prefs on exit, so stop it first. Rewrite via "cat >" to keep
        // the file's owner and SELinux label.
        String script = "am force-stop " + TERMINAL_PKG + "\nsleep 2\n"
                + "F=" + TERMINAL_SETTINGS + "\nT=/data/local/tmp/pdm_terminal_settings.xml\n"
                + "sed 's|name=\"memory_mib\" value=\"[0-9]*\"|name=\"memory_mib\" value=\"" + vmMemoryMib + "\"|' \"$F\" > \"$T\"\n"
                + "grep -q 'value=\"" + vmMemoryMib + "\"' \"$T\" || { echo 'memory_mib not found'; rm -f \"$T\"; exit 3; }\n"
                + "cat \"$T\" > \"$F\" && rm -f \"$T\"";
        RootShell.Result r = sh(script);
        String after = vmMemorySetting();
        if (r.ok() && String.valueOf(vmMemoryMib).equals(after)) {
            return new Item(name, Status.FIXED, "was " + cur + " MB (Terminal was closed; use 'Start Linux VM')", false);
        }
        return new Item(name, Status.FAIL, "could not change it (exit " + r.exitCode + "), now " + after, false);
    }

    private Item checkKernelModule() {
        String name = "Kernel module " + KMOD_NAME + " loaded";
        String stats = "cat /sys/module/" + KMOD_NAME + "/parameters/rewrites /sys/module/" + KMOD_NAME
                + "/parameters/giveups 2>/dev/null | tr '\\n' ' '";
        if (kmodLoaded()) {
            List<String> s = lines(sh(stats).out);
            return ok(name, s.isEmpty() ? null : "retries done: " + s.get(0).replace(" ", ", gave up: "));
        }
        String krel = sh("uname -r").out.trim();
        if (!KMOD_KERNEL.equals(krel)) {
            return new Item(name, Status.FAIL, "kernel is " + krel + ", module was built for " + KMOD_KERNEL
                    + "; not loading it (rebuild with kmod/build.sh)", false);
        }
        if (!fix) return new Item(name, Status.NEEDS_FIX, "not loaded (normal after a full reboot)", false);
        String src = kmodSourcePath;
        if (src == null) return new Item(name, Status.FAIL, "bundled module could not be extracted", false);
        RootShell.Result r = sh("mkdir -p /data/adb/pdm && cp '" + src + "' " + KMOD_DEST
                + " && chmod 644 " + KMOD_DEST + " && insmod " + KMOD_DEST + "\n"
                + "dmesg | grep " + KMOD_NAME + " | tail -1");
        if (kmodLoaded()) return new Item(name, Status.FIXED, "loaded", false);
        return new Item(name, Status.FAIL, "insmod failed (exit " + r.exitCode + ", see log)", false);
    }

    private Item checkThp() {
        String name = "Huge pages for VM RAM (shmem advise, defrag madvise)";
        String read = "grep -o '\\[[a-z+]*\\]' " + THP + "shmem_enabled " + THP + "defrag | tr -d '[]' | sed 's|.*:||' | paste -sd' ' -";
        String cur = sh(read).out.trim();
        if (cur.equals("advise madvise")) return ok(name, null);
        if (!fix) return new Item(name, Status.NEEDS_FIX, "shmem_enabled/defrag = " + cur, false);
        sh("echo advise > " + THP + "shmem_enabled; echo madvise > " + THP + "defrag");
        String after = sh(read).out.trim();
        if (after.equals("advise madvise")) return new Item(name, Status.FIXED, "was " + cur, false);
        return new Item(name, Status.FAIL, "now " + after, false);
    }

    private Item checkVmHugepages() {
        String name = "Linux VM config: \"hugepages\": true";
        String cur = sh("[ -f " + VM_CONFIG + " ] && grep -o '\"hugepages\": [a-z]*' " + VM_CONFIG + " || echo nofile").out.trim();
        if (cur.endsWith("true")) return ok(name, null);
        if (cur.equals("nofile")) return new Item(name, Status.FAIL, "Linux Terminal not set up yet (open it once)", false);
        if (!fix) return new Item(name, Status.NEEDS_FIX, cur.isEmpty() ? "key missing" : cur, false);
        // Rewrite via "cat >" to keep owner + SELinux label; the Terminal must not be running.
        RootShell.Result r = sh("am force-stop " + TERMINAL_PKG + "\nsleep 2\n"
                + "T=/data/local/tmp/pdm_vm_config.json\n"
                + "sed 's/\"hugepages\": false/\"hugepages\": true/' " + VM_CONFIG + " > $T\n"
                + "grep -q '\"hugepages\": true' $T || { echo 'hugepages key not found'; rm -f $T; exit 3; }\n"
                + "cat $T > " + VM_CONFIG + " && rm -f $T");
        if (r.ok()) return new Item(name, Status.FIXED, "was " + cur + " (Terminal was closed; use 'Start Linux VM')", false);
        return new Item(name, Status.FAIL, "could not change it (exit " + r.exitCode + ")", false);
    }

    private boolean kmodLoaded() {
        return sh("grep -q '^" + KMOD_NAME + " ' /proc/modules && echo yes; true").out.contains("yes");
    }

    /** memory_mib value, "unset" if the key is missing, or "nofile". */
    private String vmMemorySetting() {
        return sh("F=" + TERMINAL_SETTINGS + "\n"
                + "if [ -f \"$F\" ]; then grep -o 'name=\"memory_mib\" value=\"[0-9]*\"' \"$F\" | grep -o '[0-9]*\"$' | tr -d '\"' | grep . || echo unset; "
                + "else echo nofile; fi").out.trim();
    }

    // "Start Linux VM": clean start of the Terminal VM with host memory prepared, so the VM's RAM
    // can be pinned at boot (Debian's pretouch-ram service does the pinning). Closes a running VM.
    // Three stages, so the app can show progress per stage.

    /** Stage 1: close the Terminal (stops its VM), reserve free RAM, enable huge pages, free and compact RAM. */
    static RootShell.Result vmFreeRam(RootShell.Logger log) {
        return RootShell.run("am force-stop " + TERMINAL_PKG + "\nsleep 2\n"
                + "echo " + watermarkScaleFactor + " > /proc/sys/vm/watermark_scale_factor\n"
                + "echo advise > " + THP + "shmem_enabled\necho madvise > " + THP + "defrag\n"
                + "sync\necho 3 > /proc/sys/vm/drop_caches\n"
                // repeated compaction frees more 2 MB blocks for the VM's huge pages
                + "for i in 1 2 3; do echo 1 > /proc/sys/vm/compact_memory; done\nsleep 1\n"
                + "grep -E 'MemFree|MemAvailable' /proc/meminfo\n"
                + "echo \"free 2MB/4MB blocks: $(awk '/Normal/{print $13\"/\"$14}' /proc/buddyinfo)\"", log, 60);
    }

    /** True if the Linux Terminal's VM process (crosvm) is running. */
    static boolean vmRunning(RootShell.Logger log) {
        return RootShell.run("pidof crosvm_debian", log, 10).ok();
    }

    /** Closes the Linux Terminal app, which stops its VM, and waits until crosvm is gone. */
    static RootShell.Result vmStop(RootShell.Logger log) {
        return RootShell.run("am force-stop " + TERMINAL_PKG + "\n"
                + "for i in $(seq 1 15); do pidof crosvm_debian >/dev/null || { echo \"VM stopped\"; exit 0; }; sleep 1; done\n"
                + "echo 'VM still running after 15 s'; exit 1", log, 30);
    }

    /** Stage 2: open the Terminal and wait until its VM process exists. */
    static RootShell.Result vmLaunch(RootShell.Logger log) {
        return RootShell.run("am start -n " + TERMINAL_PKG + "/.LauncherActivity\n"
                + "for i in $(seq 1 25); do p=$(pidof crosvm_debian); [ -n \"$p\" ] && break; sleep 1; done\n"
                + "[ -n \"$p\" ] || { echo 'VM did not start within 25 s'; exit 5; }\n"
                + "echo \"VM started (crosvm pid $p)\"", log, 40);
    }

    /** Stage 3: the VM must survive its first 15 s (that's when pretouch-ram pins all its RAM). */
    static RootShell.Result vmSurvivesBoot(RootShell.Logger log) {
        return RootShell.run("p=$(pidof crosvm_debian)\n"
                + "[ -n \"$p\" ] || { echo 'VM process is gone'; exit 6; }\n"
                + "sleep 15\n"
                + "kill -0 $p 2>/dev/null || { echo 'VM died during boot'; exit 6; }\n"
                + "grep ShmemPmdMapped /proc/$p/smaps_rollup\n"
                + "grep VmLck /proc/$p/status", log, 40);
    }

    // --- 8. Zygisk -----------------------------------------------------------------------------

    private Item checkZygisk() {
        String name = "Zygisk injected (Vector loaded in zygote)";
        RootShell.Result r = sh("[ -x " + ZYGISKD + " ] || { echo 'zygiskd not executable'; exit 126; }\n"
                + ZYGISKD + " status", 20);
        List<String> missing = new ArrayList<>();
        if (!ZYGOTE_OK.matcher(r.out).find()) missing.add("zygote_states:1");
        if (!INJECT_OK.matcher(r.out).find()) missing.add("inject_state:1");
        if (!MODULES64_VECTOR.matcher(r.out).find()) missing.add("zygisk_vector in modules64");
        if (missing.isEmpty()) return ok(name, null);
        // Normal right after temp root: zygote started before KernelSU was loaded.
        return new Item(name, Status.NEEDS_SOFT_REBOOT, "missing: " + String.join(", ", missing), false);
    }

    // --- 9. HyperDesktop in system_server ------------------------------------------------------

    private Item checkHyperDesktop(Item zygisk, Item vector) {
        String name = "HyperDesktop active in system_server";
        // Lines of the newest module log written by the current system_server pid
        // (LSPosed log lines carry "...  <pid>:  <tid> ...").
        RootShell.Result r = sh("pid=$(pidof system_server)\n"
                + "f=$(ls -t " + LSPD_LOG_GLOB + " 2>/dev/null | head -1)\n"
                + "echo \"pid=$pid log=$f uptime=$(ps -o etime= -p \"$pid\" 2>/dev/null)\"\n"
                + "[ -n \"$pid\" ] && [ -n \"$f\" ] || exit 0\n"
                + "grep -E \"(^|[^0-9])$pid:\" \"$f\" | grep -E '\\[diag\\] system_server|mirror-policy' | tail -n 20\n"
                + "echo '--- last diag lines, any pid ---'\n"
                + "grep -F '[diag] system_server' \"$f\" | tail -n 3", 20);

        String current = r.out;
        int marker = current.indexOf("--- last diag lines");
        if (marker >= 0) current = current.substring(0, marker);
        String lastDiag = null;
        for (String line : lines(current)) {
            if (line.contains("mirror-policy OK")) return ok(name, null);
            if (line.contains("[diag] system_server")) lastDiag = line.trim();
        }
        if (lastDiag != null) {
            return new Item(name, Status.FAIL, "module loaded but mirror-policy not OK: " + lastDiag, false);
        }
        if (!zygisk.isOk()) return new Item(name, Status.NEEDS_SOFT_REBOOT, "waiting for Zygisk injection", false);
        if (!vector.isOk()) {
            return new Item(name, Status.NEEDS_SOFT_REBOOT, "Vector config changed or not yet verified", false);
        }
        if (softRebootAttempts >= 1) {
            return new Item(name, Status.FAIL, "no [diag] system_server line from the current system_server "
                    + "despite a soft reboot; check the Vector scope ('system') and the module log", false);
        }
        return new Item(name, Status.NEEDS_SOFT_REBOOT, "no [diag] line from the current system_server", false);
    }

    // --- helpers -------------------------------------------------------------------------------

    private RootShell.Result sh(String script) {
        return RootShell.run(script, log);
    }

    private RootShell.Result sh(String script, long timeoutSeconds) {
        return RootShell.run(script, log, timeoutSeconds);
    }

    private static Item ok(String name, String detail) {
        return new Item(name, Status.OK, detail, false);
    }

    private static List<String> lines(String s) {
        List<String> out = new ArrayList<>();
        for (String l : s.split("\n")) if (!l.trim().isEmpty()) out.add(l.trim());
        return out;
    }

    private static String firstLine(String s) {
        List<String> l = lines(s);
        return l.isEmpty() ? "" : l.get(0);
    }

    private static String orUnknown(String s) {
        return s.isEmpty() ? "unknown" : s;
    }
}
