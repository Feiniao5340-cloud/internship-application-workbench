package com.getjobs.worker.manager;

import com.getjobs.worker.boss.InternshipFailureNotifier;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class CrossPlatformAdaptationTest {
    @Test void selectsUniquePosixChromeRootProcessAndIgnoresHelperSubprocesses() {
        Path profile = Path.of("/Users/demo/workbench/app/data/parallel/browsers/boss").toAbsolutePath().normalize();
        String pStr = profile.toString();
        String ps = "  5120 Thu Dec 10 10:00:01 2026 /Applications/Google Chrome.app/Contents/MacOS/Google Chrome --user-data-dir=/Users/demo/Library/Application Support/Google/Chrome\n"
                + "  6201 Thu Dec 10 10:15:12 2026 /Applications/Google Chrome.app/Contents/MacOS/Google Chrome --headless=new --user-data-dir=" + pStr + " --no-first-run\n"
                + "  6202 Thu Dec 10 10:15:13 2026 /Applications/Google Chrome.app/Contents/MacOS/Google Chrome --type=renderer --user-data-dir=" + pStr + "\n"
                + "  6203 Thu Dec 10 10:15:13 2026 /Applications/Google Chrome.app/Contents/MacOS/Google Chrome --type=gpu-process --user-data-dir=" + pStr + "\n";
        var found = PlaywrightManager.selectUniquePosixBrowser(ps, profile);
        assertNotNull(found);
        assertEquals(6201L, found.pid());
        assertEquals("Thu Dec 10 10:15:12 2026", found.lstart());

        // Ambiguous duplicate root processes must return null (refuse to kill)
        String dup = ps + "  6999 Thu Dec 10 10:16:00 2026 /Applications/Google Chrome.app/Contents/MacOS/Google Chrome --user-data-dir=" + pStr + "\n";
        assertNull(PlaywrightManager.selectUniquePosixBrowser(dup, profile));
    }

    @Test void buildsSafeMacOsascriptCommandsUsingArgv() {
        String[] hideCmd = BackgroundChromeMac.buildVisibilityCommand(4321, false);
        assertEquals("osascript", hideCmd[0]);
        assertEquals("4321", hideCmd[3]);
        assertEquals("false", hideCmd[4]);

        // Verify notification text with quotes does not break AppleScript because argv is used
        List<String> notifyCmd = InternshipFailureNotifier.buildMacNotificationCommand(new JSONObject()
                .put("platform", "boss")
                .put("type", "daily_limit")
                .put("message", "包含\"双引号\"和\\反斜杠的提醒"));
        assertEquals("osascript", notifyCmd.get(0));
        assertTrue(notifyCmd.get(3).contains("BOSS直聘"));
        assertTrue(notifyCmd.get(4).contains("\"双引号\""));
    }
}
