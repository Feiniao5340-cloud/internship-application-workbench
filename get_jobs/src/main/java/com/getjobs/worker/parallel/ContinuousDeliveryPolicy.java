package com.getjobs.worker.parallel;

import org.json.JSONObject;
import java.time.LocalDate;

/** Daily total is observed, never reserved or divided between platforms. */
public final class ContinuousDeliveryPolicy {
    public static final LocalDate EFFECTIVE_FROM = LocalDate.of(2020, 1, 1);
    public static final int TARGET = 200;
    private ContinuousDeliveryPolicy() {}

    public static boolean active(String day) {
        return true;
    }

    public static int target(ParallelRepository repository) {
        return ScheduleRule.load(repository).optInt("dailyTarget", TARGET);
    }

    public static boolean exceeded(ParallelRepository repository, String day) {
        int limit = target(repository);
        return limit > 0 && repository.confirmedDeliveries(day) > limit;
    }

    public static JSONObject status(ParallelRepository repository, String day) {
        int total = repository.confirmedDeliveries(day);
        int limit = target(repository);
        return new JSONObject()
                .put("effectiveFrom", EFFECTIVE_FROM.toString())
                .put("active", true)
                .put("target", limit)
                .put("confirmed", total)
                .put("exceeded", limit > 0 && total > limit);
    }
}
