// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

/**
 * Charge limit through Xiaomi's charger driver: {@code smart_charge/soc_limit} = 80 makes the
 * driver's "soc_limit" vote switch charging off at 80 % (cable and wireless); 0 = no limit.
 * The phone then runs from the charger without charging the battery. The value is lost at every
 * reboot, so the app applies it again (app start, background refresh, after a soft reboot).
 */
final class Battery {

    static final int LIMIT_PERCENT = 80;
    private static final String SOC_LIMIT = "/sys/class/xm_power/charger/smart_charge/soc_limit";

    private Battery() {
    }

    /** Current limit in percent (0 = none), or -1 if this phone has no such control / no root. */
    static int limit(RootShell.Logger log) {
        RootShell.Result r = RootShell.run("cat " + SOC_LIMIT, log, 10);
        if (!r.ok()) return -1;
        try {
            return Integer.parseInt(r.out.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Turns the 80 % limit on or off; prints the value read back. */
    static RootShell.Result setLimit(boolean on, RootShell.Logger log) {
        return RootShell.run("echo " + (on ? LIMIT_PERCENT : 0) + " > " + SOC_LIMIT + "\ncat " + SOC_LIMIT, log, 10);
    }

    /** One snapshot of battery and charger, for the battery card. */
    static final class Info {
        int percent = -1;
        String status = "";
        /** Battery current in µA: negative = charging on this phone, positive = draining. */
        long currentUa;
        long voltageUv;
        /** Battery temperature in tenths of °C. */
        int tempDeci;
        boolean usb;
        boolean wireless;
        /** USB charger type as the kernel reports it, e.g. USB_DCP, USB_PD, USB_HVDCP. */
        String usbType = "";
        long usbVoltageUv;
        long usbCurrentUa;
        int quickChargeType;
        int limit = -1;
        /** The driver's soc_limit vote: false = charging held off by the limit. */
        boolean limitAllowsCharging = true;

        boolean plugged() {
            return usb || wireless;
        }

        /** Power into (+) or out of (-) the battery, in watts. */
        double batteryWatts() {
            return -currentUa / 1e6 * voltageUv / 1e6;
        }

        double chargerWatts() {
            return usbVoltageUv / 1e6 * usbCurrentUa / 1e6;
        }

        /** True for plain 5 V USB without any fast-charging protocol. */
        boolean slowCharger() {
            return usb && quickChargeType == 0
                    && (usbType.endsWith("SDP") || usbType.endsWith("DCP") || usbType.endsWith("CDP"));
        }

        String chargerName() {
            if (wireless && !usb) return "Wireless charger";
            switch (usbType.replace("USB_", "")) {
                case "SDP": return "USB port (computer)";
                case "CDP": return "USB charging port";
                case "DCP": return "Basic USB charger";
                case "PD": return "USB-PD fast charger";
                case "PD_PPS": case "PPS": return "USB-PD PPS fast charger";
                case "HVDCP": case "HVDCP_3": case "HVDCP_3P5": return "Quick Charge charger";
                default: return usbType.isEmpty() ? "Charger" : usbType;
            }
        }
    }

    static Info read(RootShell.Logger log) {
        RootShell.Result r = RootShell.run("B=/sys/class/power_supply/battery; U=/sys/class/power_supply/usb; "
                + "W=/sys/class/power_supply/wireless\n"
                + "echo pct=$(cat $B/capacity) st=$(cat $B/status) i=$(cat $B/current_now) v=$(cat $B/voltage_now) "
                + "t=$(cat $B/temp) usb=$(cat $U/online) wl=$(cat $W/online 2>/dev/null) ut=$(cat $U/type) "
                + "uv=$(cat $U/voltage_now) ui=$(cat $U/current_now) qc=$(cat /sys/class/qcom-battery/quick_charge_type 2>/dev/null) "
                + "lim=$(cat " + SOC_LIMIT + " 2>/dev/null) "
                + "vote=$(grep -o 'buck eff_client:soc_limit [01]' /sys/class/xm_power/charger/charge_interface/charge_enable | grep -o '[01]$' | head -1)",
                log, 10);
        Info in = new Info();
        for (String kv : r.out.trim().split("\\s+")) {
            int eq = kv.indexOf('=');
            if (eq < 0) continue;
            String k = kv.substring(0, eq), v = kv.substring(eq + 1);
            try {
                switch (k) {
                    case "pct": in.percent = Integer.parseInt(v); break;
                    case "st": in.status = v; break;
                    case "i": in.currentUa = Long.parseLong(v); break;
                    case "v": in.voltageUv = Long.parseLong(v); break;
                    case "t": in.tempDeci = Integer.parseInt(v); break;
                    case "usb": in.usb = v.equals("1"); break;
                    case "wl": in.wireless = v.equals("1"); break;
                    case "ut": in.usbType = v; break;
                    case "uv": in.usbVoltageUv = Long.parseLong(v); break;
                    case "ui": in.usbCurrentUa = Long.parseLong(v); break;
                    case "qc": in.quickChargeType = Integer.parseInt(v); break;
                    case "lim": in.limit = Integer.parseInt(v); break;
                    case "vote": in.limitAllowsCharging = !v.equals("0"); break;
                    default: break;
                }
            } catch (NumberFormatException ignored) {
                // leave the default for a value the kernel didn't give
            }
        }
        return in;
    }

    /** Re-applies the user's choice if the driver lost it (e.g. after a reboot). Quiet; cheap. */
    static void enforce(android.content.Context c, RootShell.Logger log) {
        if (!Settings.chargeLimit(c)) return;
        if (limit(log) != LIMIT_PERCENT) setLimit(true, log);
    }
}
