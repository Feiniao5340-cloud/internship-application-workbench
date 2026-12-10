package com.getjobs.worker.parallel;

import com.getjobs.worker.boss.InternshipPolicy;
import org.json.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Cross-platform daily delivery report generator (no Python dependency required). */
public final class DailyReportService {
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private DailyReportService() {}

    public static String redactPaths(String text) {
        if (text == null || text.isBlank()) return "";
        String s = text.replaceAll("[A-Za-z]:[\\\\/][^\\s；，,）)]+", "[本机路径]");
        s = s.replaceAll("(?:/Users|/home)/[^/\\s；，,）)]+(?:/[^\\s；，,）)]*)*", "[本机路径]");
        return s.trim();
    }

    public static JSONObject generate(ParallelRepository repo, LocalDate day) {
        LocalDate targetDay = day == null ? LocalDate.now(RoundDispatcher.ZONE) : day;
        String dayStr = targetDay.toString();
        JSONObject profile = repo.document("_global", "profile");
        String jobType = InternshipPolicy.jobType(profile);
        String jobTypeLabel = InternshipPolicy.jobTypeLabel(jobType);
        JSONObject schedRule = ScheduleRule.load(repo);
        LocalTime endTime = ScheduleRule.endTime(schedRule);
        ZonedDateTime now = ZonedDateTime.now(RoundDispatcher.ZONE);
        boolean partial = targetDay.equals(now.toLocalDate()) && now.toLocalTime().isBefore(endTime);

        Map<String, PlatformStats> stats = new LinkedHashMap<>();
        for (String id : Platforms.IDS) {
            if (Platforms.available(id)) stats.put(id, new PlatformStats(id, Platforms.label(id)));
        }

        Instant start = targetDay.atStartOfDay(RoundDispatcher.ZONE).toInstant();
        Instant end = start.plusSeconds(86400);

        for (String id : stats.keySet()) {
            PlatformStats ps = stats.get(id);
            JSONArray rounds = repo.rounds(id);
            Set<String> dayRoundIds = new HashSet<>();
            for (int i = 0; i < rounds.length(); i++) {
                JSONObject r = rounds.getJSONObject(i);
                Instant startedAt = parseInstant(r.optString("startedAt"));
                if (startedAt == null || startedAt.isBefore(start) || !startedAt.isBefore(end)) continue;
                String rid = r.optString("id");
                if (rid.isBlank()) continue;
                dayRoundIds.add(rid);
                ps.rounds++;
                ps.preExcluded += r.optInt("preExcluded", 0);
                ps.cacheHits += r.optInt("cacheHits", 0);
                ps.readFailed += r.optInt("readFailed", 0);
            }
            Set<String> seenJobs = new HashSet<>();
            for (String rid : dayRoundIds) {
                JSONObject candidates = repo.candidates(id, rid);
                for (String jobId : candidates.keySet()) {
                    JSONObject e = candidates.getJSONObject(jobId);
                    JSONObject job = e.optJSONObject("job");
                    JSONObject res = e.optJSONObject("result");
                    if (seenJobs.add(jobId)) {
                        ps.screened++;
                        String dec = res == null ? "review" : res.optString("decision", "review");
                        switch (dec) {
                            case "apply" -> ps.apply++;
                            case "skip" -> ps.skip++;
                            default -> ps.review++;
                        }
                    }
                    String status = e.optString("status");
                    if ("complete".equals(status) && !e.optBoolean("alreadySubmittedOnPlatform")) {
                        if (ps.deliveredIds.add(jobId)) {
                            ps.delivered.add(new JSONObject()
                                    .put("title", job == null ? "" : job.optString("title"))
                                    .put("company", job == null ? "" : job.optString("company"))
                                    .put("city", job == null ? "" : job.optString("city"))
                                    .put("salary", job == null ? "" : job.optString("salary")));
                        }
                    } else if (Set.of("uncertain", "native_attempted", "text_confirmed", "image_only").contains(status)) {
                        ps.uncertainIds.add(jobId);
                    }
                }
            }
        }

        List<String> eventLines = new ArrayList<>();
        JSONArray events = repo.events();
        for (int i = 0; i < events.length() && eventLines.size() < 20; i++) {
            JSONObject ev = events.getJSONObject(i);
            Instant at = parseInstant(ev.optString("at"));
            if (at == null || at.isBefore(start) || !at.isBefore(end)) continue;
            String label = Platforms.available(ev.optString("platform")) ? Platforms.label(ev.optString("platform")) : "工作台";
            eventLines.add("- `" + at.atZone(RoundDispatcher.ZONE).format(TIME_FMT) + "` " + label + "：" + redactPaths(ev.optString("message")));
        }

        int totalDelivered = stats.values().stream().mapToInt(p -> p.delivered.size()).sum();
        int totalScreened = stats.values().stream().mapToInt(p -> p.screened).sum();
        int totalPreExcluded = stats.values().stream().mapToInt(p -> p.preExcluded).sum();
        int totalCacheHits = stats.values().stream().mapToInt(p -> p.cacheHits).sum();

        StringBuilder md = new StringBuilder();
        md.append("# 求职投递日报（").append(jobTypeLabel).append("模式 · ").append(dayStr).append("）\n\n");
        md.append("- 状态：").append(partial ? "截至当前（当日计划结束时间 " + endTime.format(TIME_FMT) + "）" : "当日已汇总").append("\n");
        md.append("- 确认有效投递：**").append(totalDelivered).append(" 份**（库内统计 ").append(repo.confirmedDeliveries(dayStr)).append(" 份）\n");
        md.append("- 累计筛选候选：").append(totalScreened).append(" 个，预筛跳过 ").append(totalPreExcluded)
                .append(" 次，复用旧判 ").append(totalCacheHits).append(" 次\n\n");
        md.append("## 各平台汇总\n\n");
        md.append("| 平台 | 轮次 | 筛选候选 | 符合/待定/不符 | 确认投递 | 待核实 | 预筛跳过 |\n");
        md.append("| --- | ---: | ---: | --- | ---: | ---: | ---: |\n");
        JSONArray platformsJson = new JSONArray();
        for (PlatformStats ps : stats.values()) {
            boolean pausedByMode = "shixiseng".equals(ps.id) && !InternshipPolicy.JOB_TYPE_INTERN.equals(jobType);
            String labelCell = pausedByMode ? ps.label + "（全职模式已暂停）" : ps.label;
            md.append("| ").append(labelCell).append(" | ").append(ps.rounds)
                    .append(" | ").append(ps.screened)
                    .append(" | ").append(ps.apply).append(" / ").append(ps.review).append(" / ").append(ps.skip)
                    .append(" | ").append(ps.delivered.size())
                    .append(" | ").append(ps.uncertainIds.size())
                    .append(" | ").append(ps.preExcluded).append(" |\n");
            platformsJson.put(new JSONObject()
                    .put("id", ps.id).put("label", ps.label).put("pausedByMode", pausedByMode)
                    .put("rounds", ps.rounds).put("screened", ps.screened)
                    .put("apply", ps.apply).put("review", ps.review).put("skip", ps.skip)
                    .put("deliveredCount", ps.delivered.size()).put("uncertainCount", ps.uncertainIds.size())
                    .put("preExcluded", ps.preExcluded).put("cacheHits", ps.cacheHits)
                    .put("delivered", new JSONArray(ps.delivered)));
        }

        md.append("\n## 确认投递清单\n\n");
        if (totalDelivered == 0) {
            md.append("当日暂无新增确认投递。\n");
        } else {
            for (PlatformStats ps : stats.values()) {
                if (ps.delivered.isEmpty()) continue;
                md.append("### ").append(ps.label).append("（").append(ps.delivered.size()).append(" 份）\n\n");
                for (JSONObject item : ps.delivered) {
                    md.append("- **").append(item.optString("title")).append("** · ")
                            .append(item.optString("company"));
                    if (!item.optString("city").isBlank()) md.append(" · ").append(item.optString("city"));
                    if (!item.optString("salary").isBlank()) md.append(" · ").append(item.optString("salary"));
                    md.append("\n");
                }
                md.append("\n");
            }
        }

        if (!eventLines.isEmpty()) {
            md.append("## 异常与提醒记录（最多 20 条）\n\n");
            for (String line : eventLines) md.append(line).append("\n");
        }

        return new JSONObject()
                .put("date", dayStr)
                .put("jobType", jobType)
                .put("jobTypeLabel", jobTypeLabel)
                .put("partial", partial)
                .put("totalDelivered", totalDelivered)
                .put("totalScreened", totalScreened)
                .put("totalPreExcluded", totalPreExcluded)
                .put("totalCacheHits", totalCacheHits)
                .put("platforms", platformsJson)
                .put("markdown", md.toString());
    }

    public static Path resolveReportDir() {
        Path parent = Path.of("..").toAbsolutePath().normalize();
        if (Files.isDirectory(parent.resolve("outputs"))) {
            return parent.resolve("outputs").resolve("日报");
        }
        return parent.resolve("reports");
    }

    public static JSONObject save(ParallelRepository repo, LocalDate day) throws IOException {
        JSONObject report = generate(repo, day);
        Path dir = resolveReportDir();
        Files.createDirectories(dir);
        String baseName = "求职投递日报-" + report.getString("date");
        Path mdPath = dir.resolve(baseName + ".md");
        Path jsonPath = dir.resolve(baseName + ".json");
        Files.writeString(mdPath, report.getString("markdown"), StandardCharsets.UTF_8);
        Files.writeString(jsonPath, report.toString(2), StandardCharsets.UTF_8);
        return report.put("savedMarkdownPath", mdPath.toString()).put("savedJsonPath", jsonPath.toString());
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) return null;
        try { return Instant.parse(value.trim()); } catch (Exception e) { return null; }
    }

    private static final class PlatformStats {
        final String id, label;
        int rounds, screened, apply, skip, review, preExcluded, cacheHits, readFailed;
        final Set<String> deliveredIds = new LinkedHashSet<>();
        final Set<String> uncertainIds = new LinkedHashSet<>();
        final List<JSONObject> delivered = new ArrayList<>();
        PlatformStats(String id, String label) { this.id = id; this.label = label; }
    }
}
