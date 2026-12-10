package com.getjobs.worker.boss;

import com.getjobs.worker.manager.PlaywrightManager;
import com.microsoft.playwright.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class InternshipBrowserAbortTest {
    @TempDir Path directory;
    @Test void recoveryClosesOnlyTheExactIsolatedProfileAndUnblocksItsRead() {
        String executable=System.getProperty("internship.test-browser");
        Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows")&&executable!=null);
        Path target=directory.resolve("独立 测试账号"),other=directory.resolve("other");
        try(Playwright pw=Playwright.create()) {
            var options=new BrowserType.LaunchPersistentContextOptions().setHeadless(false).setExecutablePath(Path.of(executable))
                    .setArgs(List.of("--window-position=-32000,-32000","--no-first-run"));
            try(BrowserContext unrelated=pw.chromium().launchPersistentContext(other,options)) {
                BrowserContext context=pw.chromium().launchPersistentContext(target,options);
                Page page=context.newPage();Page control=unrelated.newPage();
                PlaywrightManager manager=new PlaywrightManager().isolated("boss",target,true,false);
                manager.abortOwnedBrowserForStall();
                assertThrows(PlaywrightException.class,()->page.locator("body").count());
                assertEquals(2,((Number)control.evaluate("1+1")).intValue());
            }
        }
    }
}
