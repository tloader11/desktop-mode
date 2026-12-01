// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Starting, stopping and reading the state of the two Linux environments, shared by the app,
 * the Quick Settings tiles, the launcher shortcuts and the running notification.
 */
final class LinuxSession {

    /** What runs right now, plus the Linux VM's health while it runs. */
    static final class State {
        /** Chroot.status(): "running", "stopped", "not installed (...)", "partly running (...)", ... */
        String chroot = "unknown";
        boolean vmRunning;
        /** VM health; -1 = unknown */
        long vmPinnedMb = -1;
        long vmHugeMb = -1;
        int vmMemoryMb = -1;
        String vmUptime;
        long kmodRetries = -1;
        long kmodGiveups = -1;

        boolean chrootRunning() {
            return chroot.equals("running") || chroot.startsWith("partly");
        }

        boolean anyRunning() {
            return chrootRunning() || vmRunning;
        }
    }

    private static final Pattern NUM = Pattern.compile("^(\\w+)=(.*)$", Pattern.MULTILINE);

    private LinuxSession() {
    }

    static State read(RootShell.Logger log) {
        State s = new State();
        s.chroot = Chroot.status(log);
        RootShell.Result r = RootShell.run("p=$(pidof crosvm_debian)\n"
                + "[ -n \"$p\" ] || { echo running=0; exit 0; }\n"
                + "echo running=1\n"
                + "echo pinned=$(awk '/^VmLck/{print $2}' /proc/$p/status)\n"
                + "echo huge=$(awk '/^ShmemPmdMapped/{print $2}' /proc/$p/smaps_rollup)\n"
                + "echo uptime=$(ps -o etime= -p $p | tr -d ' ')\n"
                // The Terminal's own setting decides the VM size; vm_config.json keeps an old value.
                + "echo memory=$(grep -o 'name=\"memory_mib\" value=\"[0-9]*' /data/data/" + Checks.TERMINAL_PKG
                + "/shared_prefs/terminal_settings.xml 2>/dev/null | grep -o '[0-9]*$')\n"
                + "echo retries=$(cat /sys/module/" + Checks.KMOD_NAME + "/parameters/rewrites 2>/dev/null)\n"
                + "echo giveups=$(cat /sys/module/" + Checks.KMOD_NAME + "/parameters/giveups 2>/dev/null)", log, 15);
        Matcher m = NUM.matcher(r.out);
        while (m.find()) {
            String k = m.group(1), v = m.group(2).trim();
            switch (k) {
                case "running": s.vmRunning = v.equals("1"); break;
                case "pinned": s.vmPinnedMb = kbToMb(v); break;
                case "huge": s.vmHugeMb = kbToMb(v); break;
                case "uptime": s.vmUptime = v.isEmpty() ? null : v; break;
                case "memory": s.vmMemoryMb = (int) parse(v); break;
                case "retries": s.kmodRetries = parse(v); break;
                case "giveups": s.kmodGiveups = parse(v); break;
                default: break;
            }
        }
        if (s.vmMemoryMb <= 0) s.vmMemoryMb = Checks.vmMemoryMib;
        return s;
    }

    /** One line for the Terminal card / notification, e.g. "4.0 of 4.0 GB locked · 3.9 GB huge pages · up 12:03". */
    static String vmHealth(State s) {
        if (!s.vmRunning) return null;
        StringBuilder b = new StringBuilder();
        if (s.vmPinnedMb >= 0) {
            b.append(gb(s.vmPinnedMb)).append(" of ").append(gb(s.vmMemoryMb)).append(" GB RAM locked");
        }
        if (s.vmHugeMb > 0) b.append(" · ").append(gb(s.vmHugeMb)).append(" GB in huge pages");
        if (s.vmUptime != null) b.append(" · up ").append(s.vmUptime);
        return b.toString();
    }

    /** Fully locked RAM is what keeps the VM from crashing; true once it is (nearly) all locked. */
    static boolean vmFullyPinned(State s) {
        return s.vmRunning && s.vmPinnedMb >= 0 && s.vmPinnedMb >= s.vmMemoryMb * 0.97;
    }

    private static String gb(long mb) {
        return String.format(java.util.Locale.US, "%.1f", mb / 1024.0);
    }

    private static long kbToMb(String v) {
        long kb = parse(v);
        return kb < 0 ? -1 : kb / 1024;
    }

    private static long parse(String v) {
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // --- actions without UI (tiles, shortcuts) -------------------------------------------------

    /** Same steps as the app's "Start chroot", without the checklist. */
    static RootShell.Result startChroot(RootShell.Logger log) {
        RootShell.Result r = Chroot.checkInstalled(log);
        if (r.ok()) r = Chroot.mount(log);
        if (r.ok()) r = Chroot.x11(log);
        if (r.ok()) r = Chroot.plasma(log);
        if (r.ok()) r = Chroot.waitForPlasma(log);
        return r;
    }

    /** Same steps as the app's "Start VM" (free RAM, launch, survive boot). */
    static RootShell.Result startVm(RootShell.Logger log) {
        RootShell.Result r = Checks.vmFreeRam(log);
        if (r.ok()) r = Checks.vmLaunch(log);
        if (r.ok()) r = Checks.vmSurvivesBoot(log);
        return r;
    }

    static RootShell.Result stopChroot(RootShell.Logger log) {
        return Chroot.stop(log);
    }

    static RootShell.Result stopVm(RootShell.Logger log) {
        return Checks.vmStop(log);
    }

    /** Brings the Debian desktop's window (Termux:X11) to the front, on the monitor if connected. */
    static RootShell.Result showChroot(RootShell.Logger log) {
        return Chroot.x11(log);
    }
}
