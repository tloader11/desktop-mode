// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The single place where root commands are executed. Every command runs in a fresh {@code su}
 * process (script written to its stdin); exit code, stdout and stderr are logged.
 *
 * <p>Root on the target device is temporary: a full reboot boots the stock kernel and loses it.
 * Commands that could cause a full reboot or power-off are therefore refused here, and the only
 * way to restart the framework is {@link #softReboot}, which restarts userspace only.
 */
final class RootShell {

    interface Logger {
        void log(String line);
    }

    static final class Result {
        final int exitCode;
        final String out;
        final String err;

        Result(int exitCode, String out, String err) {
            this.exitCode = exitCode;
            this.out = out;
            this.err = err;
        }

        boolean ok() {
            return exitCode == 0;
        }
    }

    /** Detached so it survives this app being killed when zygote restarts. */
    private static final String SOFT_REBOOT_CMD =
            "setsid nohup /data/adb/ksud soft-reboot >/data/local/tmp/pdm_softreboot.log 2>&1 </dev/null &";

    // "reboot" not preceded by a word char or '-': blocks reboot, /system/bin/reboot, svc power reboot,
    // but not "ksud soft-reboot". The soft-reboot itself is only allowed via softReboot().
    private static final Pattern FORBIDDEN = Pattern.compile(
            "(?<![\\w-])reboot|soft-reboot|\\bsvc\\s+power\\b|powerctl|sysrq|\\bshutdown\\b|\\bpoweroff\\b|\\bhalt\\b",
            Pattern.CASE_INSENSITIVE);

    private static final long DEFAULT_TIMEOUT_S = 30;
    private static final int MAX_LOGGED_CHARS = 6000;

    private RootShell() {
    }

    static Result run(String script, Logger log) {
        return run(script, log, DEFAULT_TIMEOUT_S);
    }

    static Result run(String script, Logger log, long timeoutSeconds) {
        return run(script, log, timeoutSeconds, true);
    }

    /** Like {@link #run}, but stdout is not logged (bulk data, e.g. a file as base64). */
    static Result runQuietOutput(String script, Logger log, long timeoutSeconds) {
        return run(script, log, timeoutSeconds, false);
    }

    private static Result run(String script, Logger log, long timeoutSeconds, boolean logOut) {
        if (FORBIDDEN.matcher(script).find()) {
            throw new SecurityException("Refusing command that could (soft-)reboot the device: " + script);
        }
        return exec(script, log, timeoutSeconds, logOut);
    }

    /** Restarts zygote/system_server via KernelSU. The kernel, and with it temporary root, stays. */
    static Result softReboot(Logger log) {
        log.log("Issuing SOFT reboot (ksud soft-reboot). Kernel and temporary root stay loaded.");
        return exec(SOFT_REBOOT_CMD, log, 15, true);
    }

    private static Result exec(String script, Logger log, long timeoutSeconds, boolean logOut) {
        log.log("$ " + script.trim().replace("\n", "\n  "));
        Process process;
        try {
            // --mount-master: run in the global mount namespace. Without it, Android's app data
            // isolation hides other apps' /data/data dirs (e.g. the Linux Terminal's settings) even from root.
            process = new ProcessBuilder("su", "--mount-master").start();
        } catch (IOException e) {
            log.log("  ! cannot start su: " + e.getMessage());
            return new Result(-1, "", "cannot start su: " + e.getMessage());
        }

        Collector out = new Collector(process.getInputStream());
        Collector err = new Collector(process.getErrorStream());
        out.start();
        err.start();

        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write((script + "\nexit\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // su exited before reading (e.g. root denied); exit code and stderr say why.
        }

        int code;
        try {
            if (process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                code = process.exitValue();
            } else {
                process.destroyForcibly();
                code = -2;
                log.log("  ! timed out after " + timeoutSeconds + " s");
            }
            out.join(2000);
            err.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            code = -3;
        }

        Result result = new Result(code, out.text(), err.text());
        log.log("  exit=" + code);
        if (logOut) logStream(log, "  | ", result.out);
        else log.log("  | (" + result.out.length() + " chars of output, not logged)");
        logStream(log, "  ! ", result.err);
        return result;
    }

    private static void logStream(Logger log, String prefix, String text) {
        String t = text.trim();
        if (t.isEmpty()) return;
        if (t.length() > MAX_LOGGED_CHARS) {
            t = t.substring(0, MAX_LOGGED_CHARS) + "\n... (" + (text.length() - MAX_LOGGED_CHARS) + " more chars)";
        }
        log.log(prefix + t.replace("\n", "\n" + prefix));
    }

    private static final class Collector extends Thread {
        private final InputStream in;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        Collector(InputStream in) {
            this.in = in;
            setDaemon(true);
        }

        @Override
        public void run() {
            byte[] chunk = new byte[4096];
            try (InputStream s = in) {
                int n;
                while ((n = s.read(chunk)) > 0) {
                    synchronized (buf) {
                        buf.write(chunk, 0, n);
                    }
                }
            } catch (IOException ignored) {
                // stream closed when the process ends or is destroyed
            }
        }

        String text() {
            synchronized (buf) {
                return new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
        }
    }
}
