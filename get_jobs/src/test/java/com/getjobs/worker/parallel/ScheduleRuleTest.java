package com.getjobs.worker.parallel;

import org.json.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ScheduleRuleTest {
    @TempDir Path dir;

    @Test void validatesCustomTimeWindowWeekdaysFrequencyAndDailyTarget() {
        JSONObject ok = ScheduleRule.normalizeAndValidate(new JSONObject()
                .put("startTime", "09:30")
                .put("endTime", "20:00")
                .put("daysOfWeek", new JSONArray(List.of(1, 2, 3, 4, 5)))
                .put("frequencyMode", "interval")
                .put("intervalMinutes", 90)
                .put("cooldownMinutes", 15)
                .put("dailyTarget", 120));
        assertEquals("09:30", ok.getString("startTime"));
        assertEquals("20:00", ok.getString("endTime"));
        assertEquals(5, ok.getJSONArray("daysOfWeek").length());
        assertEquals("interval", ok.getString("frequencyMode"));
        assertEquals(90, ok.getInt("intervalMinutes"));
        assertEquals(120, ok.getInt("dailyTarget"));

        assertThrows(IllegalArgumentException.class, () -> ScheduleRule.normalizeAndValidate(new JSONObject().put("startTime", "18:00").put("endTime", "17:00")));
        assertThrows(IllegalArgumentException.class, () -> ScheduleRule.normalizeAndValidate(new JSONObject().put("daysOfWeek", new JSONArray())));
        assertThrows(IllegalArgumentException.class, () -> ScheduleRule.normalizeAndValidate(new JSONObject().put("intervalMinutes", 5)));
        assertThrows(IllegalArgumentException.class, () -> ScheduleRule.normalizeAndValidate(new JSONObject().put("frequencyMode", "weird")));
    }

    @Test void respectsCustomWindowWeekdaysAndIntervalFrequencyInDispatcher() {
        ParallelRepository repo = new ParallelRepository(dir.resolve("sched.db"));
        // 2026-11-02 is Monday (1); configure 09:00-18:00 Mon-Fri, interval 60 min
        repo.document("_global", "schedule_config", ScheduleRule.normalizeAndValidate(new JSONObject()
                .put("startTime", "09:00")
                .put("endTime", "18:00")
                .put("daysOfWeek", new JSONArray(List.of(1, 2, 3, 4, 5)))
                .put("frequencyMode", "interval")
                .put("intervalMinutes", 60)
                .put("dailyTarget", 100)));

        List<JSONObject> started = new ArrayList<>();
        Map<String, RoundDispatcher.Worker> workers = new LinkedHashMap<>();
        workers.put("shixiseng", new RoundDispatcher.Worker() {
            boolean running;
            public boolean running() { return running; }
            public String blocked(String day) { return ""; }
            public void start(JSONObject job) { started.add(job); running = true; }
            public void stop() { running = false; }
            public JSONObject outcome(JSONObject job) { return new JSONObject().put("failed", false); }
        });

        RoundDispatcher dispatcher = new RoundDispatcher(repo, workers, "shixiseng"::equals);
        dispatcher.setEnabled(true);

        // Monday 08:30 (before 09:00) -> should NOT start
        dispatcher.clock = Clock.fixed(ZonedDateTime.of(2026, 11, 2, 8, 30, 0, 0, RoundDispatcher.ZONE).toInstant(), RoundDispatcher.ZONE);
        dispatcher.tick();
        assertEquals(0, started.size());

        // Monday 09:05 (first 60-min slot: 09:00 -> recommend) -> starts
        dispatcher.clock = Clock.fixed(ZonedDateTime.of(2026, 11, 2, 9, 5, 0, 0, RoundDispatcher.ZONE).toInstant(), RoundDispatcher.ZONE);
        dispatcher.tick();
        assertEquals(1, started.size());
        assertEquals("recommend", started.getFirst().getString("source"));

        // Finish round, still in 09:00-10:00 slot (09:20) -> should NOT start again yet
        workers.get("shixiseng").stop();
        dispatcher.clock = Clock.fixed(ZonedDateTime.of(2026, 11, 2, 9, 20, 0, 0, RoundDispatcher.ZONE).toInstant(), RoundDispatcher.ZONE);
        dispatcher.tick();
        assertEquals(1, started.size());

        // Monday 10:05 (second 60-min slot: 10:00 -> search) -> starts second round
        dispatcher.clock = Clock.fixed(ZonedDateTime.of(2026, 11, 2, 10, 5, 0, 0, RoundDispatcher.ZONE).toInstant(), RoundDispatcher.ZONE);
        dispatcher.tick();
        assertEquals(2, started.size());
        assertEquals("search", started.get(1).getString("source"));

        // Saturday 2026-11-07 10:05 (not in Mon-Fri) -> should NOT start
        workers.get("shixiseng").stop();
        dispatcher.clock = Clock.fixed(ZonedDateTime.of(2026, 11, 7, 10, 5, 0, 0, RoundDispatcher.ZONE).toInstant(), RoundDispatcher.ZONE);
        dispatcher.tick();
        assertEquals(2, started.size());
    }
}
