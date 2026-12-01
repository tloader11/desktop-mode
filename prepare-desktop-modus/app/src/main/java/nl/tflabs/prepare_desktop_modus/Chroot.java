// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

/**
 * The Debian chroot desktop (KDE Plasma on Termux:X11). This is separate from the Linux Terminal
 * app's VM: it runs directly on Android's kernel from /data/local/debian, controlled by
 * {@code debian-chroot.sh} (bundled as an asset, installed to {@link #SCRIPT}).
 */
final class Chroot {

    static final String SCRIPT_ASSET = "debian-chroot.sh";
    static final String SCRIPT = "/data/local/debian-chroot.sh";

    /** Set by MainActivity: where the bundled script was extracted (app files dir). */
    static volatile String scriptSourcePath;

    /**
     * termux-va (MediaCodec daemon for VA-API video decoding in the chroot): bundled binaries, installed
     * to {@link #TVA_DIR}; debian-chroot.sh starts the daemon with Debian when GPU acceleration is on.
     */
    static final String[] TVA_ASSETS = {"termux-va", "tva-probe"};
    static final String TVA_DIR = "/data/local/termux-va";

    /** Set by MainActivity: extracted paths of {@link #TVA_ASSETS} (null entries if missing). */
    static volatile String[] tvaSourcePaths = new String[0];

    private Chroot() {
    }

    /** Installs the bundled script if it differs, then runs one of its commands. */
    private static RootShell.Result script(String cmd, RootShell.Logger log, long timeoutS) {
        StringBuilder install = new StringBuilder();
        String src = scriptSourcePath;
        if (src != null) install.append(installIfChanged(src, SCRIPT));
        String[] tva = tvaSourcePaths;
        for (int i = 0; i < tva.length; i++) {
            if (tva[i] == null) continue;
            if (install.indexOf("mkdir -p " + TVA_DIR) < 0) install.append("mkdir -p " + TVA_DIR + "\n");
            install.append(installIfChanged(tva[i], TVA_DIR + "/" + TVA_ASSETS[i]));
        }
        return RootShell.run(install + "sh " + SCRIPT + " " + cmd, log, timeoutS);
    }

    private static String installIfChanged(String src, String dst) {
        return "cmp -s '" + src + "' " + dst + " || { cp '" + src + "' " + dst
                + " && chmod 755 " + dst + " && echo 'installed " + dst + "'; }\n";
    }

    // "Start" in stages (the script's "start" = mount + x11 + plasma), so the app can show progress.

    static RootShell.Result mount(RootShell.Logger log) {
        return script("mount", log, 30);
    }

    /** Starts the Termux:X11 server and opens its window (monitor if connected). */
    static RootShell.Result x11(RootShell.Logger log) {
        return script("x11", log, 30);
    }

    static RootShell.Result plasma(RootShell.Logger log) {
        return script("plasma", log, 20);
    }

    /** Waits up to 45 s until plasmashell runs in the chroot; on failure prints the end of its log. */
    static RootShell.Result waitForPlasma(RootShell.Logger log) {
        return RootShell.run("for i in $(seq 1 45); do\n"
                + "  sh " + SCRIPT + " status | grep -q plasma=running && { echo \"Plasma up after ${i} s\"; exit 0; }\n"
                + "  sleep 1\ndone\n"
                + "echo 'Plasma not running after 45 s; end of /tmp/plasma.log:'\n"
                + "tail -n 8 /data/local/debian/tmp/plasma.log\nexit 1", log, 60);
    }

    static RootShell.Result stop(RootShell.Logger log) {
        return script("stop", log, 30);
    }

    /** Succeeds when nothing of the chroot desktop is running any more. */
    static RootShell.Result verifyStopped(RootShell.Logger log) {
        return RootShell.run("s=$(sh " + SCRIPT + " status); echo \"$s\"\n"
                + "case \"$s\" in *xserver=stopped*plasma=stopped*) exit 0;; *) exit 1;; esac", log, 20);
    }

    /** Fails with exit 2 if Debian is not installed in /data/local/debian. */
    static RootShell.Result checkInstalled(RootShell.Logger log) {
        return RootShell.run("[ -x /data/local/debian/usr/bin/startplasma-x11 ] "
                + "&& echo 'Debian + KDE Plasma found in /data/local/debian' "
                + "|| { echo 'Debian chroot with KDE Plasma not installed at /data/local/debian'; exit 2; }", log, 10);
    }

    /** Human-readable one-liner, e.g. "running" / "stopped" / "not installed". */
    /**
     * GPU acceleration in the chroot, from the last {@link #status} call: "on", "off", or
     * "unavailable" (driver not installed; see chroot/gpu-driver-install.sh).
     */
    static volatile String gpuState = "unavailable";

    /** Turns GPU acceleration on or off; takes effect the next time the desktop starts. */
    static RootShell.Result gpu(boolean on, RootShell.Logger log) {
        return script("gpu " + (on ? "on" : "off"), log, 15);
    }

    static String status(RootShell.Logger log) {
        RootShell.Result r = RootShell.run("[ -f " + SCRIPT + " ] || { echo noscript; exit 0; }\n"
                + "[ -d /data/local/debian/usr ] || { echo noinstall; exit 0; }\n"
                + "sh " + SCRIPT + " status", log, 20);
        String out = r.out.trim();
        gpuState = out.contains("gpu=on") ? "on" : out.contains("gpu=off") ? "off" : "unavailable";
        if (!r.ok()) return "unknown (no root?)";
        if (out.equals("noinstall")) return "not installed (/data/local/debian missing)";
        if (out.equals("noscript")) return "stopped";
        boolean x = out.contains("xserver=running");
        boolean p = out.contains("plasma=running");
        if (x && p) return "running";
        if (!x && !p) return "stopped";
        return "partly running (" + out + ")";
    }
}
