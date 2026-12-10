package com.getjobs.worker.parallel;

import org.json.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

/** User-configurable schedule window, active weekdays, repeat frequency, and daily confirmed target. */
public final class ScheduleRule {
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");
    private ScheduleRule() {}

    public static JSONObject defaults() {
        return new JSONObject()
                .put("startTime", "07:00")
                .put("endTime", "17:00")
                .put("daysOfWeek", new JSONArray(List.of(1, 2, 3, 4, 5, 6, 7)))
                .put("frequencyMode", "continuous")
                .put("cooldownMinutes", 0)
                .put("intervalMinutes", 60)
                .put("dailyTarget", ContinuousDeliveryPolicy.TARGET);
    }

    public static JSONObject load(ParallelRepository repository) {
        JSONObject result = defaults();
        if (repository == null) return result;
        JSONObject saved = repository.document("_global", "schedule_config");
        for (String key : saved.keySet()) result.put(key, saved.get(key));
        return result;
    }

    public static JSONObject normalizeAndValidate(JSONObject input) {
        JSONObject merged = defaults();
        if (input != null) {
            for (String key : input.keySet()) {
                if (!merged.has(key)) throw new IllegalArgumentException("未知定时字段：" + key);
                merged.put(key, input.get(key));
            }
        }
        LocalTime start = parseTime(merged.optString("startTime", ""), "开始时间");
        LocalTime end = parseTime(merged.optString("endTime", ""), "结束时间");
        if (!end.isAfter(start) || Duration.between(start, end).toMinutes() < 30) {
            throw new IllegalArgumentException("结束时间必须晚于开始时间至少 30 分钟");
        }
        merged.put("startTime", start.format(HHMM));
        merged.put("endTime", end.format(HHMM));

        JSONArray rawDays = merged.optJSONArray("daysOfWeek");
        if (rawDays == null || rawDays.isEmpty()) {
            throw new IllegalArgumentException("请至少选择一个运行星期");
        }
        TreeSet<Integer> uniqueDays = new TreeSet<>();
        for (int i = 0; i < rawDays.length(); i++) {
            int day = rawDays.optInt(i, -1);
            if (day < 1 || day > 7) throw new IllegalArgumentException("运行星期须在 1（周一）至 7（周日）之间");
            uniqueDays.add(day);
        }
        merged.put("daysOfWeek", new JSONArray(uniqueDays));

        String mode = merged.optString("frequencyMode", "continuous").trim();
        if (!Set.of("continuous", "interval").contains(mode)) {
            throw new IllegalArgumentException("重复频次模式无效，仅支持 continuous 或 interval");
        }
        merged.put("frequencyMode", mode);

        int cooldown = merged.optInt("cooldownMinutes", -1);
        if (cooldown < 0 || cooldown > 180) {
            throw new IllegalArgumentException("连续模式轮次间隔须在 0—180 分钟之间");
        }
        merged.put("cooldownMinutes", cooldown);

        int interval = merged.optInt("intervalMinutes", -1);
        if (interval < 15 || interval > 720) {
            throw new IllegalArgumentException("固定周期重复频次须在 15—720 分钟之间");
        }
        merged.put("intervalMinutes", interval);

        int target = merged.optInt("dailyTarget", -1);
        if (target < 0 || target > 2000) {
            throw new IllegalArgumentException("每日投递总上限须在 0—2000 之间（0 表示不限总量）");
        }
        merged.put("dailyTarget", target);
        return merged;
    }

    public static LocalTime startTime(JSONObject rule) {
        return parseTime(rule.optString("startTime", "07:00"), "开始时间");
    }

    public static LocalTime endTime(JSONObject rule) {
        return parseTime(rule.optString("endTime", "17:00"), "结束时间");
    }

    public static Set<Integer> activeDays(JSONObject rule) {
        Set<Integer> days = new TreeSet<>();
        JSONArray arr = rule.optJSONArray("daysOfWeek");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                int v = arr.optInt(i, -1);
                if (v >= 1 && v <= 7) days.add(v);
            }
        }
        if (days.isEmpty()) days.addAll(List.of(1, 2, 3, 4, 5, 6, 7));
        return days;
    }

    public static boolean isActiveDay(JSONObject rule, LocalDate date) {
        return activeDays(rule).contains(date.getDayOfWeek().getValue());
    }

    public static boolean withinWindow(JSONObject rule, ZonedDateTime now) {
        if (!isActiveDay(rule, now.toLocalDate())) return false;
        LocalTime t = now.toLocalTime();
        return !t.isBefore(startTime(rule)) && t.isBefore(endTime(rule));
    }

    public static boolean pastEnd(JSONObject rule, ZonedDateTime now) {
        return !now.toLocalTime().isBefore(endTime(rule));
    }

    public static Instant endInstant(JSONObject rule, LocalDate date) {
        return date.atTime(endTime(rule)).atZone(RoundDispatcher.ZONE).toInstant();
    }

    /** Align a candidate instant into the next allowed operating window (same day or next active day). */
    public static Instant alignToWindow(JSONObject rule, Instant candidate) {
        ZonedDateTime dt = candidate.atZone(RoundDispatcher.ZONE);
        LocalTime start = startTime(rule);
        LocalTime end = endTime(rule);
        for (int offset = 0; offset <= 7; offset++) {
            LocalDate d = dt.toLocalDate().plusDays(offset);
            if (!isActiveDay(rule, d)) continue;
            if (offset == 0) {
                if (dt.toLocalTime().isBefore(start)) return d.atTime(start).atZone(RoundDispatcher.ZONE).toInstant();
                if (dt.toLocalTime().isBefore(end)) return candidate;
            } else {
                return d.atTime(start).atZone(RoundDispatcher.ZONE).toInstant();
            }
        }
        return dt.toLocalDate().plusDays(1).atTime(start).atZone(RoundDispatcher.ZONE).toInstant();
    }

    /** Compute the current fixed-interval slot start and its 0-based index from startTime. */
    public static Slot currentIntervalSlot(JSONObject rule, ZonedDateTime now) {
        LocalTime start = startTime(rule);
        int interval = Math.max(15, rule.optInt("intervalMinutes", 60));
        long minutesSinceStart = Duration.between(start, now.toLocalTime()).toMinutes();
        int index = (int) Math.max(0, minutesSinceStart / interval);
        ZonedDateTime slotStart = now.toLocalDate().atTime(start).plusMinutes((long) index * interval).atZone(RoundDispatcher.ZONE);
        ZonedDateTime windowEnd = now.toLocalDate().atTime(endTime(rule)).atZone(RoundDispatcher.ZONE);
        ZonedDateTime slotEnd = slotStart.plusMinutes(interval);
        if (slotEnd.isAfter(windowEnd)) slotEnd = windowEnd;
        return new Slot(index, slotStart, slotEnd);
    }

    public record Slot(int index, ZonedDateTime start, ZonedDateTime deadline) {}

    private static LocalTime parseTime(String text, String label) {
        try {
            return LocalTime.parse(text.trim(), HHMM);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + "格式无效，请使用 HH:mm（例如 09:00）");
        }
    }
}
