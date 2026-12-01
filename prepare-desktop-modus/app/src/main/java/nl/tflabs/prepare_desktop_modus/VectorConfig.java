// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Vector's module config (which modules are enabled, and their scope), read straight from its
 * database. The Vector CLI starts a Java VM for every call (0.4-1.3 s each); this is one root call
 * of ~0.2 s. Changes still go through the CLI, which keeps the daemon's cache in sync.
 */
final class VectorConfig {

    static final String CLI = "/data/adb/modules/zygisk_vector/cli";
    private static final String DB = "/data/adb/lspd/config/modules_config.db";

    /** Set by MainActivity: the app's cache dir, where the database copy is opened. */
    static volatile File cacheDir;

    final boolean cliPresent;
    final boolean daemonRunning;
    /** null if the config could be read; otherwise why not. */
    final String error;
    private final Map<String, Boolean> enabled = new HashMap<>();
    /** "app/user" entries per module package. */
    private final Map<String, Set<String>> scope = new HashMap<>();

    private VectorConfig(boolean cliPresent, boolean daemonRunning, String error) {
        this.cliPresent = cliPresent;
        this.daemonRunning = daemonRunning;
        this.error = error;
    }

    /** Listed by Vector (installed as a module) at all. */
    boolean listed(String pkg) {
        return enabled.containsKey(pkg);
    }

    boolean enabled(String pkg) {
        return Boolean.TRUE.equals(enabled.get(pkg));
    }

    /** Scope of a module as "app/user" entries, e.g. "system/0". */
    Set<String> scope(String pkg) {
        Set<String> s = scope.get(pkg);
        return s == null ? new HashSet<>() : s;
    }

    static VectorConfig read(RootShell.Logger log) {
        // The database is copied as base64 (stdout is text) with its write-ahead log, which holds
        // the latest changes until Vector checkpoints them. The rollback journal is left out.
        RootShell.Result r = RootShell.runQuietOutput("[ -x " + CLI + " ] && echo cli=1\n"
                + "pidof vectord >/dev/null && echo daemon=1\n"
                + "D=" + DB + "\n"
                + "[ -f \"$D\" ] || { echo nodb; exit 0; }\n"
                + "echo --db; base64 \"$D\" || exit 1\n"
                + "[ -f \"$D-wal\" ] && { echo --wal; base64 \"$D-wal\"; }\n"
                + "echo --end", log, 15);
        String out = r.out;
        boolean cli = out.contains("cli=1");
        boolean daemon = out.contains("daemon=1");
        if (out.contains("nodb")) return new VectorConfig(cli, daemon, DB + " missing");
        int db = out.indexOf("--db\n");
        int end = out.indexOf("--end");
        if (!r.ok() || db < 0 || end < 0) {
            return new VectorConfig(cli, daemon, "could not read " + DB + " (exit " + r.exitCode + ")");
        }
        int wal = out.indexOf("--wal\n");
        String dbB64 = out.substring(db + 5, wal >= 0 ? wal : end);
        String walB64 = wal >= 0 ? out.substring(wal + 6, end) : null;

        File dir = cacheDir;
        if (dir == null) return new VectorConfig(cli, daemon, "no cache dir");
        File copy = null;
        try {
            copy = File.createTempFile("vector", ".db", dir);
            write(copy, Base64.decode(dbB64, Base64.DEFAULT));
            if (walB64 != null) write(new File(copy.getPath() + "-wal"), Base64.decode(walB64, Base64.DEFAULT));
            VectorConfig c = new VectorConfig(cli, daemon, null);
            // Read-write: SQLite needs to build the -shm index to read the -wal. It's our own copy.
            try (SQLiteDatabase sql = SQLiteDatabase.openDatabase(copy.getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
                try (Cursor m = sql.rawQuery("SELECT module_pkg_name, enabled FROM modules", null)) {
                    while (m.moveToNext()) c.enabled.put(m.getString(0), m.getInt(1) == 1);
                }
                try (Cursor s = sql.rawQuery("SELECT m.module_pkg_name, s.app_pkg_name, s.user_id "
                        + "FROM scope s JOIN modules m ON m.mid = s.mid", null)) {
                    while (s.moveToNext()) {
                        c.scope.computeIfAbsent(s.getString(0), k -> new HashSet<>()).add(s.getString(1) + "/" + s.getInt(2));
                    }
                }
            }
            log.log("  Vector config: " + c.enabled + ", scope " + c.scope);
            return c;
        } catch (IOException | RuntimeException e) {
            return new VectorConfig(cli, daemon, "could not read " + DB + ": " + e.getMessage());
        } finally {
            if (copy != null) {
                for (String suffix : new String[]{"", "-wal", "-shm", "-journal"}) {
                    //noinspection ResultOfMethodCallIgnored
                    new File(copy.getPath() + suffix).delete();
                }
            }
        }
    }

    private static void write(File f, byte[] data) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(data);
        }
    }
}
