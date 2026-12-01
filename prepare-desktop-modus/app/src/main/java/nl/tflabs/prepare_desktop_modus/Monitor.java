// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.content.Context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The external monitor: which display it is, its modes, and whether apps open fullscreen on it.
 * Read from {@code dumpsys display}; the window mode is changed with {@code cmd window}.
 *
 * <p>Changing the resolution: HyperOS's SurfaceFlinger refuses every mode change for an external
 * display ("Attempt to set desired display modes for external display"), so Android's
 * {@code cmd display set-user-preferred-display-mode} is stored but never applied. Instead the
 * Qualcomm DisplayPort driver is told to offer only the chosen mode ({@code edid_modes} in debugfs)
 * and the monitor is re-plugged in software ({@code hpd} 0 → 1). Android then sees a monitor with
 * just that mode. The driver forgets it at reboot; {@link #enforce} applies it again.
 * See NOTES.md, "Monitor resolution on HyperOS".
 */
final class Monitor {

    /** Windowing modes for {@code cmd window set-display-windowing-mode}. */
    static final int WINDOWING_FULLSCREEN = 1;
    static final int WINDOWING_FREEFORM = 5;

    /** Qualcomm DisplayPort debug controls; debugfs is not mounted by default. */
    private static final String DP = "/sys/kernel/debug/drm_dp";
    private static final String MOUNT_DEBUGFS =
            "[ -e " + DP + "/edid_modes ] || mount -t debugfs debugfs /sys/kernel/debug 2>/dev/null\n";

    static final class Mode {
        final int width;
        final int height;
        final float fps;
        /** The rate exactly as it was printed. */
        final String fpsText;

        Mode(int width, int height, String fpsText) {
            this.width = width;
            this.height = height;
            this.fpsText = fpsText;
            this.fps = Float.parseFloat(fpsText);
        }

        int hz() {
            return Math.round(fps);
        }

        long pixels() {
            return (long) width * height;
        }

        boolean sameAs(Mode o) {
            return o != null && width == o.width && height == o.height && hz() == o.hz();
        }

        String label() {
            return width + " × " + height + " · " + hz() + " Hz";
        }

        /** "2560x1440@60", as stored in the settings. */
        String key() {
            return width + "x" + height + "@" + hz();
        }

        static Mode fromKey(String key) {
            Matcher m = Pattern.compile("(\\d+)x(\\d+)@(\\d+)").matcher(key == null ? "" : key);
            return m.matches() ? new Mode(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), m.group(3)) : null;
        }
    }

    static final class Info {
        int displayId;
        String name;
        Mode current;
        /** Everything the monitor offers (its EDID), not just what Android currently sees. */
        final List<Mode> modes = new ArrayList<>();
        /** True when the modes came from the DisplayPort driver, so a mode can be chosen. */
        boolean canChoose;
        /** -1 = unknown */
        int windowingMode = -1;

        boolean fullscreen() {
            return windowingMode == WINDOWING_FULLSCREEN;
        }

        boolean offers(Mode mode) {
            for (Mode m : modes) if (m.sameAs(mode)) return true;
            return false;
        }

        /**
         * The sharpest mode at a usable refresh rate (50 Hz or more) with the screen's own shape.
         * Monitors often offer native 4K only at 30 Hz over a phone's link, and some add
         * half-width modes (1920 × 2160 for picture-by-picture) that look stretched.
         */
        Mode best() {
            Mode nativeMode = null;
            for (Mode m : modes) if (nativeMode == null || m.pixels() > nativeMode.pixels()) nativeMode = m;
            if (nativeMode == null) return null;
            double aspect = (double) nativeMode.width / nativeMode.height;
            Mode best = null;
            for (Mode m : modes) {
                if (m.hz() < 50 || Math.abs((double) m.width / m.height - aspect) > 0.05) continue;
                if (best == null || m.pixels() > best.pixels()
                        || (m.pixels() == best.pixels() && m.fps > best.fps)) best = m;
            }
            return best != null ? best : nativeMode;
        }
    }

    private static final Pattern DISPLAY_ID = Pattern.compile("displayId (\\d+)");
    private static final Pattern TITLE = Pattern.compile("DisplayInfo\\{\"([^\"]*)\"");
    private static final Pattern PRODUCT = Pattern.compile("deviceProductInfo DeviceProductInfo\\{name=([^,]*),");
    private static final Pattern ACTIVE_MODE = Pattern.compile(", mode (\\d+),");
    private static final Pattern MODE = Pattern.compile(
            "\\{id=(\\d+), [^}]*?width=(\\d+), height=(\\d+), fps=([0-9.]+)");
    /** One line of drm_dp/edid_modes: "2560x1440 60 0 2720 1481 241500 0x5". */
    private static final Pattern EDID_MODE = Pattern.compile("(?m)^(\\d+)x(\\d+) (\\d+) ");

    private Monitor() {
    }

    /** The first connected external display, or null if none. */
    static Info read(RootShell.Logger log) {
        RootShell.Result r = RootShell.run("dumpsys display | grep 'mBaseDisplayInfo=.*type EXTERNAL'", log, 15);
        String line = null;
        for (String l : r.out.split("\n")) {
            if (l.contains("type EXTERNAL")) {
                line = l;
                break;
            }
        }
        if (line == null) return null;
        Info info = parse(line);
        if (info == null) return null;
        RootShell.Result w = RootShell.run("cmd window get-display-windowing-mode -d " + info.displayId, log, 10);
        info.windowingMode = parseWindowingMode(w.out);
        RootShell.Result e = RootShell.run(MOUNT_DEBUGFS + "cat " + DP + "/edid_modes", log, 10);
        List<Mode> edid = parseEdidModes(e.out);
        if (!edid.isEmpty()) {
            // edid_modes lists only the chosen mode once one is set, so the full list comes from
            // the monitor's EDID, limited to what the DisplayPort link can carry.
            RootShell.Result raw = RootShell.run(
                    "for x in /sys/class/drm/card*-DP-*/edid; do [ \"$(wc -c < $x)\" -gt 0 ] && { od -An -tx1 -v $x; break; }; done\n"
                            + "echo DPCD; head -n1 " + DP + "/dpcd 2>/dev/null", log, 10);
            int dpcd = raw.out.indexOf("DPCD");
            List<Mode> all = parseEdid(hexBytes(dpcd < 0 ? raw.out : raw.out.substring(0, dpcd)),
                    linkCapacityKbps(dpcd < 0 ? "" : raw.out.substring(dpcd)));
            info.modes.clear();
            info.modes.addAll(all);
            for (Mode m : edid) addUnique(info.modes, m);
            if (info.current != null) addUnique(info.modes, info.current);
            sort(info.modes);
            info.canChoose = true;
        }
        return info;
    }

    // --- EDID ----------------------------------------------------------------------------------

    /** Smallest mode worth offering for a desktop. */
    private static final int MIN_WIDTH = 1280, MIN_HEIGHT = 720;

    /** CEA-861 video codes (progressive ones) → width, height, Hz, pixel clock in kHz. */
    private static final int[][] VICS = {
            {4, 1280, 720, 60, 74250}, {16, 1920, 1080, 60, 148500}, {19, 1280, 720, 50, 74250},
            {31, 1920, 1080, 50, 148500}, {32, 1920, 1080, 24, 74250}, {33, 1920, 1080, 25, 74250},
            {34, 1920, 1080, 30, 74250}, {93, 3840, 2160, 24, 297000}, {94, 3840, 2160, 25, 297000},
            {95, 3840, 2160, 30, 297000}, {96, 3840, 2160, 50, 594000}, {97, 3840, 2160, 60, 594000},
            {98, 4096, 2160, 24, 297000}, {99, 4096, 2160, 25, 297000}, {100, 4096, 2160, 30, 297000},
            {101, 4096, 2160, 50, 594000}, {102, 4096, 2160, 60, 594000},
    };

    static byte[] hexBytes(String hex) {
        String[] parts = hex.trim().split("\\s+");
        byte[] b = new byte[parts.length];
        int n = 0;
        for (String p : parts) {
            if (p.length() != 2) continue;
            try {
                b[n++] = (byte) Integer.parseInt(p, 16);
            } catch (NumberFormatException ignored) {
            }
        }
        return java.util.Arrays.copyOf(b, n);
    }

    /**
     * Payload the link can carry, from the sink's DPCD caps ("0000: 12 14 c2 ..."): max link rate
     * (byte 1, × 0.27 Gbit/s) × max lanes (byte 2) × 0.8 (8b/10b). 0 = unknown (no limit applied).
     */
    static long linkCapacityKbps(String dpcdLine) {
        Matcher m = Pattern.compile("0000:\\s*([0-9a-fA-F]{2})\\s+([0-9a-fA-F]{2})\\s+([0-9a-fA-F]{2})").matcher(dpcdLine);
        if (!m.find()) return 0;
        int rate = Integer.parseInt(m.group(2), 16);
        int lanes = Integer.parseInt(m.group(3), 16) & 0x1f;
        if (rate == 0 || lanes == 0) return 0;
        return rate * 270_000L * lanes * 8 / 10;
    }

    /**
     * Every mode the EDID offers (detailed timings in the base block and CEA extensions, CEA video
     * codes, standard timings) at 1280 × 720 or more that fits the link at 24 bits per pixel.
     */
    static List<Mode> parseEdid(byte[] b, long capacityKbps) {
        List<Mode> modes = new ArrayList<>();
        if (b.length < 128) return modes;
        for (int i = 0; i < 4; i++) addTiming(modes, b, 54 + 18 * i, capacityKbps);
        for (int i = 38; i < 54; i += 2) {                       // standard timings
            int x = b[i] & 0xff, y = b[i + 1] & 0xff;
            if ((x == 1 && y == 1) || x == 0) continue;
            int w = (x + 31) * 8;
            int aspect = y >> 6;
            int h = aspect == 0 ? w * 10 / 16 : aspect == 1 ? w * 3 / 4 : aspect == 2 ? w * 4 / 5 : w * 9 / 16;
            int hz = (y & 0x3f) + 60;
            // Pixel clock unknown; reduced-blanking estimate (+~12%).
            offer(modes, w, h, String.valueOf(hz), (long) w * h * hz * 112 / 100 / 1000, capacityKbps);
        }
        for (int blk = 1; blk * 128 + 128 <= b.length; blk++) {
            int o = blk * 128;
            if ((b[o] & 0xff) != 0x02) continue;                  // CEA-861 extension
            int dtdStart = b[o + 2] & 0xff;
            for (int i = o + 4; i < o + dtdStart && i < o + 127; ) {
                int tag = (b[i] & 0xff) >> 5, len = b[i] & 0x1f;
                if (tag == 2) {
                    for (int j = i + 1; j <= i + len && j < o + 128; j++) {
                        int vic = b[j] & 0x7f;
                        for (int[] v : VICS) {
                            if (v[0] == vic) offer(modes, v[1], v[2], String.valueOf(v[3]), v[4], capacityKbps);
                        }
                    }
                }
                i += len + 1;
            }
            if (dtdStart >= 4) {
                for (int i = o + dtdStart; i + 18 <= o + 127; i += 18) addTiming(modes, b, i, capacityKbps);
            }
        }
        sort(modes);
        return modes;
    }

    /** One 18-byte detailed timing descriptor (skipped when it is a text/range descriptor). */
    private static void addTiming(List<Mode> modes, byte[] b, int i, long capacityKbps) {
        int pclk10k = (b[i] & 0xff) | (b[i + 1] & 0xff) << 8;
        if (pclk10k == 0) return;
        if ((b[i + 17] & 0x80) != 0) return;                     // interlaced
        int ha = (b[i + 2] & 0xff) | (b[i + 4] & 0xf0) << 4, hb = (b[i + 3] & 0xff) | (b[i + 4] & 0x0f) << 8;
        int va = (b[i + 5] & 0xff) | (b[i + 7] & 0xf0) << 4, vb = (b[i + 6] & 0xff) | (b[i + 7] & 0x0f) << 8;
        if (ha == 0 || va == 0) return;
        double hz = pclk10k * 10_000.0 / ((double) (ha + hb) * (va + vb));
        offer(modes, ha, va, String.valueOf(Math.round(hz)), pclk10k * 10L, capacityKbps);
    }

    private static void offer(List<Mode> modes, int w, int h, String hz, long pclkKhz, long capacityKbps) {
        if (w < MIN_WIDTH || h < MIN_HEIGHT) return;
        if (capacityKbps > 0 && pclkKhz * 24 > capacityKbps) return;
        addUnique(modes, new Mode(w, h, hz));
    }

    /** Parses one {@code mBaseDisplayInfo=DisplayInfo{...}} line. */
    static Info parse(String line) {
        Matcher id = DISPLAY_ID.matcher(line);
        if (!id.find()) return null;
        Info info = new Info();
        info.displayId = Integer.parseInt(id.group(1));

        Matcher product = PRODUCT.matcher(line);
        String productName = product.find() ? product.group(1).trim() : "";
        Matcher title = TITLE.matcher(line);
        info.name = !productName.isEmpty() ? productName : title.find() ? title.group(1) : "External screen";

        int activeId = -1;
        Matcher active = ACTIVE_MODE.matcher(line);
        if (active.find()) activeId = Integer.parseInt(active.group(1));

        Matcher m = MODE.matcher(line);
        while (m.find()) {
            Mode mode = new Mode(Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), m.group(4));
            if (Integer.parseInt(m.group(1)) == activeId) info.current = mode;
            addUnique(info.modes, mode);
        }
        sort(info.modes);
        return info;
    }

    /**
     * "display windowing mode=fullscreen for displayId=2" (names on Android 17; older versions
     * printed the number). -1 if not recognised. The display id at the end is not the mode.
     */
    static int parseWindowingMode(String out) {
        Matcher m = Pattern.compile("mode=(\\w+)").matcher(out == null ? "" : out);
        if (!m.find()) return -1;
        switch (m.group(1)) {
            case "fullscreen":
                return WINDOWING_FULLSCREEN;
            case "freeform":
                return WINDOWING_FREEFORM;
            case "undefined":
                return 0;
            default:
                try {
                    return Integer.parseInt(m.group(1));
                } catch (NumberFormatException e) {
                    return -1;
                }
        }
    }

    static List<Mode> parseEdidModes(String text) {
        List<Mode> modes = new ArrayList<>();
        Matcher m = EDID_MODE.matcher(text == null ? "" : text);
        while (m.find()) {
            addUnique(modes, new Mode(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), m.group(3)));
        }
        sort(modes);
        return modes;
    }

    private static void addUnique(List<Mode> modes, Mode mode) {
        for (Mode o : modes) if (o.sameAs(mode)) return;
        modes.add(mode);
    }

    /** Sharpest first, then fastest. */
    private static void sort(List<Mode> modes) {
        Collections.sort(modes, (a, b) -> a.pixels() != b.pixels()
                ? Long.compare(b.pixels(), a.pixels()) : Float.compare(b.fps, a.fps));
    }

    /**
     * Makes the DisplayPort driver offer only {@code mode} (null = everything again, the phone
     * picks) and re-plugs the monitor in software. Prints the resolution Android sees afterwards;
     * fails if it is not the requested one.
     */
    static RootShell.Result setMode(Mode mode, RootShell.Logger log) {
        String want = mode == null ? "0 0 0 0" : mode.width + " " + mode.height + " " + mode.hz() + " 0";
        String check = mode == null ? "" : "real " + mode.width + " x " + mode.height;
        return RootShell.run(MOUNT_DEBUGFS
                + "[ -w " + DP + "/edid_modes ] || { echo 'DisplayPort driver controls not found'; exit 1; }\n"
                // Android's own preferred mode can't be applied on HyperOS; drop any stale one.
                + "for d in $(dumpsys display | grep 'mBaseDisplayInfo=.*type EXTERNAL' | grep -o 'displayId [0-9]*' | grep -o '[0-9]*'); do "
                + "cmd display clear-user-preferred-display-mode $d >/dev/null 2>&1; done\n"
                + "echo '" + want + "' > " + DP + "/edid_modes || exit 1\n"
                + "echo 0 > " + DP + "/hpd; sleep 2; echo 1 > " + DP + "/hpd\n"
                + "i=0; now=\n"
                + "while [ $i -lt 15 ]; do sleep 1; i=$((i+1))\n"
                + "  now=$(dumpsys display | grep 'mBaseDisplayInfo=.*type EXTERNAL' | grep -o 'real [0-9]* x [0-9]*' | head -1)\n"
                + (mode == null ? "  [ -n \"$now\" ] && break\n" : "  [ \"$now\" = '" + check + "' ] && break\n")
                + "done\n"
                + "echo \"Monitor: ${now:-not back yet}\"\n"
                + (mode == null ? "[ -n \"$now\" ]" : "[ \"$now\" = '" + check + "' ]"), log, 40);
    }

    /**
     * Re-applies the saved mode for this monitor if it isn't active, e.g. after a reboot (the
     * driver forgets it). Tries at most once per boot and mode, so a mode the monitor refuses
     * doesn't make it flicker on every refresh. Returns true if it switched.
     */
    static boolean enforce(Context c, Info info, RootShell.Logger log) {
        if (info == null || !info.canChoose) return false;
        Mode saved = Mode.fromKey(Settings.monitorMode(c, info.name));
        if (saved == null || saved.sameAs(info.current) || !info.offers(saved)) return false;
        String attempt = bootId() + "|" + info.name + "|" + saved.key();
        if (attempt.equals(Settings.monitorModeAttempt(c))) return false;
        Settings.setMonitorModeAttempt(c, attempt);
        return setMode(saved, log).ok();
    }

    private static String bootId() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/sys/kernel/random/boot_id"))) {
            return r.readLine();
        } catch (Exception e) {
            return "";
        }
    }

    static RootShell.Result setFullscreen(int displayId, boolean fullscreen, RootShell.Logger log) {
        return RootShell.run("cmd window set-display-windowing-mode -d " + displayId + " "
                + (fullscreen ? WINDOWING_FULLSCREEN : WINDOWING_FREEFORM) + "\n"
                + "now=$(cmd window get-display-windowing-mode -d " + displayId + ")\n"
                + "echo \"$now\"\n"
                + "echo \"$now\" | grep -q 'mode=" + (fullscreen ? "fullscreen" : "freeform") + "'", log, 10);
    }
}
