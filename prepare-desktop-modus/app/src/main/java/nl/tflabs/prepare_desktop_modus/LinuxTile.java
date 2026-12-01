// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.app.AlertDialog;
import android.graphics.drawable.Icon;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Quick Settings tile that starts the Debian desktop or the Linux VM, or stops it (after a
 * confirmation dialog) when it already runs. The subclasses pick which one.
 */
abstract class LinuxTile extends TileService {

    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    /** One start/stop at a time per tile type. */
    private final AtomicBoolean busy = new AtomicBoolean();
    private String busyText;

    abstract String label();

    abstract int iconRes();

    abstract boolean running(LinuxSession.State s);

    abstract RootShell.Result start();

    abstract RootShell.Result stop();

    abstract String stopMessage();

    @Override
    public void onStartListening() {
        Settings.apply(this);
        refresh();
    }

    @Override
    public void onClick() {
        if (busy.get()) return;
        Tile tile = getQsTile();
        boolean on = tile != null && tile.getState() == Tile.STATE_ACTIVE;
        if (on) {
            showDialog(new AlertDialog.Builder(this)
                    .setTitle("Stop " + label() + "?")
                    .setMessage(stopMessage())
                    .setPositiveButton("Stop", (d, w) -> run("Stopping…", this::stop))
                    .setNegativeButton("Cancel", null)
                    .create());
        } else {
            run("Starting…", this::start);
        }
    }

    private interface Job {
        RootShell.Result go();
    }

    private void run(String text, Job job) {
        if (!busy.compareAndSet(false, true)) return;
        busyText = text;
        show(Tile.STATE_UNAVAILABLE, text);
        WORK.execute(() -> {
            RootShell.Result r;
            try {
                r = job.go();
            } catch (RuntimeException e) {
                r = new RootShell.Result(-1, "", e.toString());
            }
            busy.set(false);
            busyText = null;
            LinuxSession.State s = LinuxSession.read(line -> { });
            LinuxNotification.update(this, s);
            String failed = r.ok() ? null : "Failed (open the app)";
            show(running(s) ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE,
                    failed != null ? failed : running(s) ? "Running" : "Off");
        });
    }

    private void refresh() {
        if (busy.get()) {
            show(Tile.STATE_UNAVAILABLE, busyText);
            return;
        }
        WORK.execute(() -> {
            LinuxSession.State s = LinuxSession.read(line -> { });
            LinuxNotification.update(this, s);
            show(running(s) ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE, running(s) ? "Running" : "Off");
        });
    }

    private void show(int state, String subtitle) {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setLabel(label());
        tile.setSubtitle(subtitle);
        tile.setIcon(Icon.createWithResource(this, iconRes()));
        tile.setState(state);
        tile.updateTile();
    }

    /** Debian desktop (KDE Plasma in the chroot). */
    public static class Chroot extends LinuxTile {
        @Override
        String label() {
            return getString(R.string.tile_chroot);
        }

        @Override
        int iconRes() {
            return R.drawable.ic_desktop;
        }

        @Override
        boolean running(LinuxSession.State s) {
            return s.chrootRunning();
        }

        @Override
        RootShell.Result start() {
            return LinuxSession.startChroot(line -> { });
        }

        @Override
        RootShell.Result stop() {
            return LinuxSession.stopChroot(line -> { });
        }

        @Override
        String stopMessage() {
            return "Stops KDE Plasma and its X server. Unsaved work in Linux apps on that desktop is lost.";
        }
    }

    /** Linux Terminal VM. */
    public static class Vm extends LinuxTile {
        @Override
        String label() {
            return getString(R.string.tile_vm);
        }

        @Override
        int iconRes() {
            return R.drawable.ic_terminal;
        }

        @Override
        boolean running(LinuxSession.State s) {
            return s.vmRunning;
        }

        @Override
        RootShell.Result start() {
            return LinuxSession.startVm(line -> { });
        }

        @Override
        RootShell.Result stop() {
            return LinuxSession.stopVm(line -> { });
        }

        @Override
        String stopMessage() {
            return "Closes the Linux Terminal app, which shuts down its VM. Unsaved work in the VM is lost.";
        }
    }
}
