package com.getjobs.worker.manager;

import com.microsoft.playwright.BrowserContext;
import org.json.JSONObject;
import java.util.concurrent.*;

/**
 * macOS background browser window helper.
 * Uses the exact browser PID obtained from CDP and attempts to hide it via System Events;
 * if macOS Accessibility permission is not granted, gracefully falls back to off-screen window positioning
 * rather than aborting automatic screening.
 */
public final class BackgroundChromeMac implements BackgroundBrowserController {
    private final int browserPid;
    private final ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "background-chrome-mac");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;
    private int consecutiveFailures;

    BackgroundChromeMac(int pid) {
        this.browserPid = pid;
    }

    public static BackgroundChromeMac start(BrowserContext context) {
        int pid = resolveBrowserPid(context);
        BackgroundChromeMac controller = new BackgroundChromeMac(pid);
        if (pid > 0) {
            controller.trySetVisible(false);
            controller.monitor.scheduleWithFixedDelay(() -> controller.trySetVisible(false), 1200, 1200, TimeUnit.MILLISECONDS);
        }
        return controller;
    }

    static int resolveBrowserPid(BrowserContext context) {
        if (context == null || context.browser() == null) return 0;
        var session = context.browser().newBrowserCDPSession();
        try {
            JSONObject data = new JSONObject(session.send("SystemInfo.getProcessInfo").toString());
            for (Object item : data.getJSONArray("processInfo")) {
                JSONObject proc = (JSONObject) item;
                if ("browser".equals(proc.optString("type"))) return proc.getInt("id");
            }
            return 0;
        } finally {
            session.detach();
        }
    }

    static String[] buildVisibilityCommand(int pid, boolean visible) {
        String script = "on run argv\n"
                + "set targetPid to (item 1 of argv) as integer\n"
                + "set wantVisible to ((item 2 of argv) is \"true\")\n"
                + "tell application \"System Events\"\n"
                + "  set matches to every process whose unix id is targetPid\n"
                + "  if (count of matches) is 1 then\n"
                + "    set visible of (item 1 of matches) to wantVisible\n"
                + "  end if\n"
                + "end tell\n"
                + "end run";
        return new String[]{"osascript", "-e", script, String.valueOf(pid), String.valueOf(visible)};
    }

    private void trySetVisible(boolean visible) {
        if (closed && !visible) return;
        if (browserPid <= 0 || ProcessHandle.of(browserPid).map(p -> !p.isAlive()).orElse(true)) return;
        Process proc = null;
        try {
            proc = new ProcessBuilder(buildVisibilityCommand(browserPid, visible))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            boolean exited = proc.waitFor(2, TimeUnit.SECONDS);
            if (!visible) {
                if (!exited || proc.exitValue() != 0) {
                    if (++consecutiveFailures >= 3) {
                        // macOS Automation/Accessibility permission likely denied; stop hammering TCC and rely on off-screen window placement.
                        monitor.shutdownNow();
                    }
                } else {
                    consecutiveFailures = 0;
                }
            }
        } catch (Exception ignored) {
            // Accessibility permission may not be granted; off-screen positioning still keeps browser unobtrusive.
        } finally {
            if (proc != null && proc.isAlive()) proc.destroyForcibly();
        }
    }

    @Override public void ensureHealthy() {}

    @Override public synchronized void showAndClose() {
        close();
        trySetVisible(true);
    }

    @Override public synchronized void close() {
        closed = true;
        monitor.shutdownNow();
    }
}
