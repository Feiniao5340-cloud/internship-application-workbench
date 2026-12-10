package com.getjobs.worker.boss;

import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Called by failure paths only. No polling, model calls or automatic recovery. */
@Component
public class InternshipFailureNotifier {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(InternshipFailureNotifier.class);
    private final Path directory, script;
    @Value("${internship.live-enabled:false}") boolean enabled;

    public InternshipFailureNotifier() {
        this(Path.of("data", "internship", "notifications"), Path.of("..", "显示投递异常通知.ps1"));
    }

    InternshipFailureNotifier(Path directory, Path script) {
        this.directory = directory;
        this.script = script;
    }

    public static InternshipFailureNotifier isolated(Path directory, Path script, boolean enabled) {
        var notifier = new InternshipFailureNotifier(directory, script);
        notifier.enabled = enabled;
        return notifier;
    }

    public void report(String type, String round, String message) {
        report(new JSONObject().put("type", type).put("round", round).put("message", message)
                .put("paused", true).put("time", Instant.now().toString()));
    }

    public void report(JSONObject eventBody) {
        if (!enabled) return;
        try {
            Files.createDirectories(directory);
            Path event = directory.resolve(java.util.UUID.randomUUID() + ".json");
            Files.writeString(event, eventBody.toString());
            pruneOldEvents();
            launch(event);
        } catch (Exception e) {
            log.error("桌面异常通知失败，投递仍保持暂停，请查看工作台记录", e);
        }
    }

    public static List<String> buildMacNotificationCommand(JSONObject eventBody) {
        Map<String, String> platformNames = Map.of("boss", "BOSS直聘", "shixiseng", "实习僧", "zhilian", "智联招聘", "job51", "应届生实习", "lagou", "拉勾");
        String platform = eventBody.optString("platform", "");
        String label = platformNames.getOrDefault(platform, "求职投递工作台");
        String type = eventBody.optString("type", "");
        String title = switch (type) {
            case "retry_exhausted" -> label + "：连续5次重试仍未恢复";
            case "retry_recovered" -> label + "：故障已恢复";
            case "daily_limit" -> label + "：今天已停止投递";
            case "round_expired" -> label + "：排队轮次已超时";
            case "self_test" -> "求职投递工作台：通知自检";
            default -> label + "：运行提醒";
        };
        String message = eventBody.optString("message", "请查看工作台记录");
        if (message.length() > 180) message = message.substring(0, 180) + "…";
        String appleScript = "on run argv\n"
                + "display notification (item 2 of argv) with title (item 1 of argv)\n"
                + "end run";
        return List.of("osascript", "-e", appleScript, title, message);
    }

    private void pruneOldEvents() {
        try (var stream = Files.list(directory)) {
            List<Path> files = stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparingLong((Path p) -> {
                        try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0L; }
                    }).reversed())
                    .toList();
            for (int i = 50; i < files.size(); i++) {
                Files.deleteIfExists(files.get(i));
            }
        } catch (Exception ignored) {}
    }

    void launch(Path event) throws IOException {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac") || os.contains("darwin")) {
            JSONObject body = new JSONObject(Files.readString(event));
            new ProcessBuilder(buildMacNotificationCommand(body))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(directory.resolve("desktop.log").toFile()))
                    .start();
            return;
        }
        if (!os.contains("win")) {
            // Linux best-effort desktop notification via notify-send if present; otherwise rely on persisted event log.
            if (Files.isExecutable(Path.of("/usr/bin/notify-send"))) {
                JSONObject body = new JSONObject(Files.readString(event));
                List<String> macCmd = buildMacNotificationCommand(body);
                new ProcessBuilder("/usr/bin/notify-send", macCmd.get(3), macCmd.get(4))
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(directory.resolve("desktop.log").toFile()))
                        .start();
            }
            return;
        }
        Path resolvedScript = Files.isRegularFile(script) ? script : Path.of("显示投递异常通知.ps1");
        if (!Files.isRegularFile(resolvedScript)) throw new IOException("通知脚本缺失：" + script);
        String windows = System.getenv("WINDIR");
        if (windows == null) throw new IOException("当前系统未配置桌面通知脚本");
        new ProcessBuilder(Path.of(windows, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString(),
                "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass",
                "-File", resolvedScript.toAbsolutePath().normalize().toString(), "-EventFile", event.toAbsolutePath().toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(directory.resolve("desktop.log").toFile())).start();
    }
}
