package com.getjobs.worker.manager;

import com.microsoft.playwright.BrowserContext;
import java.util.Locale;

/** Cross-platform window controller for headed background browser mode. */
public interface BackgroundBrowserController extends AutoCloseable {
    void ensureHealthy();
    void showAndClose();
    @Override void close();

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows");
    }

    static boolean isMac() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("mac") || os.contains("darwin");
    }

    static long currentForeground() {
        return isWindows() ? BackgroundChromeWindows.currentForeground() : 0L;
    }

    static BackgroundBrowserController start(BrowserContext context, long foreground) {
        if (isWindows()) return BackgroundChromeWindows.start(context, foreground);
        if (isMac()) return BackgroundChromeMac.start(context);
        return new NoOpController();
    }

    final class NoOpController implements BackgroundBrowserController {
        @Override public void ensureHealthy() {}
        @Override public void showAndClose() {}
        @Override public void close() {}
    }
}
