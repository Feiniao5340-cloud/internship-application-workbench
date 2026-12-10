package com.getjobs.worker.parallel;

import org.json.*;
import java.time.*;
import java.util.*;

/** Clock-driven, single coordinator; browser workers are independent of this lock. */
public class RoundDispatcher {
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public interface Worker {
        boolean running();
        String blocked(String day);
        void start(JSONObject job);
        void stop();
        default void stopGraceful() { stop(); }
        JSONObject outcome(JSONObject job);
        default JSONObject recoverySeed() { return new JSONObject(); }
    }
    private final ParallelRepository repository;
    private final Map<String, Worker> workers;
    private final java.util.function.Predicate<String> enabled;
    private boolean recovered;
    public Clock clock = Clock.systemUTC();

    public RoundDispatcher(ParallelRepository repository, Map<String, Worker> workers, java.util.function.Predicate<String> enabled) {
        this.repository = repository;
        this.workers = workers;
        this.enabled = enabled;
    }

    public synchronized JSONObject state() {
        JSONObject s = new JSONObject().put("enabled", false).put("pending", new JSONArray()).put("active", new JSONObject())
                .put("completed", new JSONArray()).put("scheduledSlots", new JSONArray()).put("recoveries", new JSONObject())
                .put("rotation", 0).put("day", "").put("nextSources", new JSONObject()).put("sequences", new JSONObject())
                .put("nextEligibleAt", new JSONObject());
        JSONObject saved = repository.document("_global", "dispatch");
        for (String k : saved.keySet()) s.put(k, saved.get(k));
        return s;
    }

    private void save(JSONObject s) { repository.document("_global", "dispatch", s); }

    public synchronized void setEnabled(boolean enabled) {
        JSONObject s = state();
        s.put("enabled", enabled);
        if (!enabled) {
            s.put("pending", new JSONArray()).put("recoveries", new JSONObject());
            for (String p : s.getJSONObject("active").keySet()) workers.get(p).stopGraceful();
        }
        save(s);
    }

    public synchronized void enqueueManual(String platform, String source) {
        if (!Set.of("recommend", "search").contains(source)) throw new IllegalArgumentException("来源无效");
        JSONObject s = state();
        if (s.getJSONObject("active").has(platform) || workers.get(platform).running()) throw new IllegalStateException("该平台已在运行");
        for (Object item : s.getJSONArray("pending"))
            if (((JSONObject) item).getString("platform").equals(platform)) throw new IllegalStateException("该平台已有等待任务");
        Instant now = clock.instant();
        s.getJSONArray("pending").put(new JSONObject().put("id", now.atZone(ZONE).toLocalDateTime() + "|" + platform + "|manual")
                .put("platform", platform).put("source", source).put("manual", true)
                .put("triggeredAt", now.toString()).put("deadline", now.plusSeconds(1800).toString()));
        save(s);
    }

    public synchronized void tick() {
        ZonedDateTime now = clock.instant().atZone(ZONE);
        LocalDate today = now.toLocalDate();
        String day = today.toString();
        JSONObject rule = ScheduleRule.load(repository);
        Instant windowEnd = ScheduleRule.endInstant(rule, today);
        boolean inWindow = ScheduleRule.withinWindow(rule, now);
        boolean pastEnd = ScheduleRule.pastEnd(rule, now);
        JSONObject s = state();
        JSONObject active = s.getJSONObject("active");

        if (!recovered) {
            recovered = true;
            for (String p : new ArrayList<>(active.keySet())) if (!workers.get(p).running()) {
                JSONObject job = active.getJSONObject(p).put("status", "interrupted").put("message", "开发服务上次异常中断，待核对发送记录");
                s.getJSONArray("completed").put(job);
                repository.event(p, job.getString("id"), "round_failed", job.getString("message"));
                JSONObject config = repository.document(p, "config");
                config.put("holdDate", day).put("holdReason", job.getString("message"));
                repository.document(p, "config", config);
                active.remove(p);
                queueRetry(s, job, day, now, rule);
            }
        }
        for (String p : new ArrayList<>(active.keySet())) if (!workers.get(p).running()) {
            JSONObject job = active.getJSONObject(p), outcome = workers.get(p).outcome(job);
            job.put("finishedAt", clock.instant().toString()).put("outcome", outcome).put("status", outcome.optBoolean("failed") ? "failed" : "finished");
            s.getJSONArray("completed").put(job);
            active.remove(p);
            if (outcome.optBoolean("failed")) queueRetry(s, job, day, now, rule);
            else {
                if (job.optBoolean("continuous")) {
                    s.getJSONObject("nextSources").put(p, job.getString("source").equals("recommend") ? "search" : "recommend");
                    long baseCooldown = rule.optInt("cooldownMinutes", 0) * 60L;
                    boolean needSafetyCooldown = p.equals("boss") || (outcome.optJSONObject("summary") != null && outcome.getJSONObject("summary").optBoolean("sourceExhausted"));
                    long cooldownSeconds = needSafetyCooldown ? Math.max(600L, baseCooldown) : baseCooldown;
                    if (cooldownSeconds > 0) {
                        s.getJSONObject("nextEligibleAt").put(p, clock.instant().plusSeconds(cooldownSeconds).toString());
                    }
                }
                JSONObject recovery = s.getJSONObject("recoveries").optJSONObject(p);
                s.getJSONObject("recoveries").remove(p);
                if (job.optInt("retryAttempt") > 0) {
                    repository.event(p, job.getString("id"), "retry_succeeded", "故障重试已完成；平台恢复定时运行");
                    if (recovery != null && recovery.optBoolean("notified"))
                        repository.event(p, job.getString("id"), "retry_recovered", "连续故障已恢复，平台继续定时运行");
                }
            }
        }
        if (!s.optString("day").equals(day)) {
            JSONArray retained = new JSONArray();
            for (Object item : s.getJSONArray("pending")) {
                JSONObject job = (JSONObject) item;
                if (job.optInt("retryAttempt") > 0) {
                    Instant aligned = ScheduleRule.alignToWindow(rule, clock.instant());
                    LocalDate targetDate = aligned.atZone(ZONE).toLocalDate();
                    job.put("deadline", ScheduleRule.endInstant(rule, targetDate).toString());
                    retained.put(job);
                } else if (job.optBoolean("manual") && clock.instant().isBefore(Instant.parse(job.getString("deadline")))) {
                    retained.put(job);
                }
            }
            s.put("day", day).put("pending", retained).put("scheduledSlots", new JSONArray()).put("completed", new JSONArray())
                    .put("nextSources", new JSONObject()).put("sequences", new JSONObject()).put("nextEligibleAt", new JSONObject());
        }

        boolean continuous = !"interval".equals(rule.optString("frequencyMode", "continuous"));
        boolean targetExceeded = ContinuousDeliveryPolicy.exceeded(repository, day);
        if (s.optBoolean("enabled") && inWindow && !targetExceeded) {
            repairOrphanRecoveries(s, day, now, rule);
            for (String platform : workers.keySet()) if (enabled.test(platform) && !active.has(platform) && !workers.get(platform).running()
                    && !s.getJSONObject("recoveries").has(platform) && !workers.get(platform).blocked(day).isBlank() && !protectedPause(workers.get(platform).blocked(day))) {
                JSONObject seed = workers.get(platform).recoverySeed();
                seed.put("id", now.toLocalDateTime() + "|" + platform + "|recovery").put("platform", platform)
                        .put("source", seed.optString("source", now.getMinute() < 30 ? "recommend" : "search"));
                queueRetry(s, seed, day, now, rule);
            }
            if (continuous) {
                enqueueContinuous(s, day, windowEnd);
            } else if ("interval".equals(rule.optString("frequencyMode", "continuous"))) {
                enqueueIntervalSlots(s, now, rule);
            } else {
                ZonedDateTime slot = now.withMinute(now.getMinute() < 30 ? 0 : 30).withSecond(0).withNano(0);
                String source = slot.getMinute() == 0 ? "recommend" : "search";
                List<String> order = new ArrayList<>(Platforms.IDS);
                Collections.rotate(order, -s.optInt("rotation"));
                boolean added = false;
                Set<Object> known = new HashSet<>(s.getJSONArray("scheduledSlots").toList());
                for (String platform : order) {
                    String id = slot.toLocalDateTime() + "|" + platform;
                    if (!known.contains(id) && enabled.test(platform)) {
                        s.getJSONArray("scheduledSlots").put(id);
                        if (s.getJSONObject("recoveries").has(platform)) continue;
                        s.getJSONArray("pending").put(new JSONObject().put("id", id).put("platform", platform).put("source", source)
                                .put("triggeredAt", slot.toInstant().toString()).put("deadline", slot.plusMinutes(30).toInstant().toString()));
                        added = true;
                    }
                }
                if (added) s.put("rotation", (s.optInt("rotation") + 1) % Platforms.IDS.size());
            }
        }
        JSONArray pending = s.getJSONArray("pending");
        for (int i = 0; i < pending.length(); ) {
            if (targetExceeded) break; // Observe confirmed totals only; no shared send reservations.
            JSONObject job = pending.getJSONObject(i);
            String platform = job.getString("platform"), blocked = workers.get(platform).blocked(day);
            if (!job.optBoolean("manual") && !enabled.test(platform)) {
                job.put("status", "skipped").put("message", "该平台设置已停用，不再启动排队轮次").put("finishedAt", clock.instant().toString());
                s.getJSONArray("completed").put(job);
                s.getJSONObject("recoveries").remove(platform);
                pending.remove(i);
                continue;
            }
            if (job.optInt("retryAttempt") > 0 && protectedPause(blocked)) {
                s.getJSONObject("recoveries").remove(platform);
                pending.remove(i);
                continue;
            }
            if (job.optInt("retryAttempt") == 0 && s.getJSONObject("recoveries").has(platform)) {
                pending.remove(i);
                continue;
            }
            if (job.optInt("retryAttempt") > 0 && (!inWindow || clock.instant().isBefore(Instant.parse(job.getString("notBefore"))))) {
                i++;
                continue;
            }
            boolean expired = !clock.instant().isBefore(Instant.parse(job.getString("deadline"))) || (!job.optBoolean("manual") && (!ScheduleRule.isActiveDay(rule, today) || pastEnd));
            if (expired && job.optInt("retryAttempt") > 0) {
                Instant nextDue = ScheduleRule.alignToWindow(rule, clock.instant());
                job.put("notBefore", nextDue.toString()).put("deadline", ScheduleRule.endInstant(rule, nextDue.atZone(ZONE).toLocalDate()).toString());
                expired = false;
                if (!inWindow || clock.instant().isBefore(nextDue)) {
                    i++;
                    continue;
                }
            }
            if (expired || (!blocked.isBlank() && job.optInt("retryAttempt") == 0)) {
                job.put("status", expired ? "expired" : "skipped").put("message", expired ? "时段已过，未补跑" : blocked).put("finishedAt", clock.instant().toString());
                s.getJSONArray("completed").put(job);
                pending.remove(i);
                if (expired && (job.optBoolean("manual") || inWindow))
                    repository.event(platform, job.getString("id"), "round_expired", "排队时段已过，未运行；请检查平台耗时与并发容量");
                continue;
            }
            long occupied = workers.entrySet().stream().filter(e -> active.has(e.getKey()) || e.getValue().running()).count();
            if (occupied >= 3 || active.has(platform) || workers.get(platform).running()) { i++; continue; }
            if (!job.optBoolean("manual") && !s.optBoolean("enabled")) { i++; continue; }
            Instant start = clock.instant(), slotDeadline = Instant.parse(job.getString("deadline"));
            Instant sliceDeadline = start.plusSeconds(30 * 60);
            if (sliceDeadline.isAfter(slotDeadline)) sliceDeadline = slotDeadline;
            pending.remove(i);
            job.put("startedAt", start.toString()).put("slotDeadline", slotDeadline.toString()).put("deadline", sliceDeadline.toString());
            active.put(platform, job);
            // Persist ownership before a worker can make any external side effect.
            save(s);
            try { workers.get(platform).start(job); }
            catch (Exception e) {
                active.remove(platform);
                job.put("status", "failed").put("message", e.getMessage());
                s.getJSONArray("completed").put(job);
                repository.event(platform, job.getString("id"), "round_failed", e.getMessage());
                JSONObject config = repository.document(platform, "config");
                config.put("holdDate", day).put("holdReason", e.getMessage());
                repository.document(platform, "config", config);
                queueRetry(s, job, day, now, rule);
            }
        }
        save(s);
    }

    private void enqueueIntervalSlots(JSONObject s, ZonedDateTime now, JSONObject rule) {
        ScheduleRule.Slot slot = ScheduleRule.currentIntervalSlot(rule, now);
        String source = (slot.index() % 2 == 0) ? "recommend" : "search";
        List<String> order = new ArrayList<>(Platforms.IDS);
        Collections.rotate(order, -s.optInt("rotation"));
        boolean added = false;
        Set<Object> known = new HashSet<>(s.getJSONArray("scheduledSlots").toList());
        for (String platform : order) {
            String id = slot.start().toLocalDateTime() + "|" + platform + "|interval-" + rule.optInt("intervalMinutes", 60);
            if (!known.contains(id) && enabled.test(platform)) {
                s.getJSONArray("scheduledSlots").put(id);
                if (s.getJSONObject("recoveries").has(platform)) continue;
                s.getJSONArray("pending").put(new JSONObject().put("id", id).put("platform", platform).put("source", source)
                        .put("triggeredAt", slot.start().toInstant().toString()).put("deadline", slot.deadline().toInstant().toString()));
                added = true;
            }
        }
        if (added) s.put("rotation", (s.optInt("rotation") + 1) % Platforms.IDS.size());
    }

    private void enqueueContinuous(JSONObject s, String day, Instant windowEnd) {
        if (Duration.between(clock.instant(), windowEnd).toSeconds() < 180) return;
        JSONObject active = s.getJSONObject("active"), recoveries = s.getJSONObject("recoveries");
        for (String platform : workers.keySet()) {
            String eligible = s.getJSONObject("nextEligibleAt").optString(platform);
            if (!eligible.isBlank() && clock.instant().isBefore(Instant.parse(eligible))) continue;
            if (!enabled.test(platform) || active.has(platform) || workers.get(platform).running() || recoveries.has(platform) || !workers.get(platform).blocked(day).isBlank()) continue;
            boolean queued = false;
            for (Object item : s.getJSONArray("pending")) if (((JSONObject) item).getString("platform").equals(platform)) { queued = true; break; }
            if (queued) continue;
            int sequence = s.getJSONObject("sequences").optInt(platform) + 1;
            s.getJSONObject("sequences").put(platform, sequence);
            String source = s.getJSONObject("nextSources").optString(platform, "recommend");
            s.getJSONArray("pending").put(new JSONObject().put("id", day + "|" + platform + "|continuous-" + sequence)
                    .put("platform", platform).put("source", source).put("continuous", true).put("triggeredAt", clock.instant().toString())
                    .put("deadline", windowEnd.toString()));
        }
    }

    public static boolean protectedPause(String reason) {
        return reason.contains("用户手动暂停") || reason.contains("暂停请求") || reason.contains("人工处理")
                || reason.contains("访问受限") || reason.contains("操作频繁") || reason.contains("账号异常") || reason.contains("安全验证")
                || reason.contains("今日已达到上限") || reason.contains("今日上限") || reason.contains("今天已停止投递")
                || reason.contains("仅支持实习岗位");
    }

    /** A recovery marker is not a task: it must have a running or queued owner. */
    private void repairOrphanRecoveries(JSONObject s, String day, ZonedDateTime now, JSONObject rule) {
        JSONObject recoveries = s.getJSONObject("recoveries"), active = s.getJSONObject("active");
        for (String platform : new ArrayList<>(recoveries.keySet())) {
            if (active.has(platform) || workers.get(platform).running()) continue;
            boolean queued = false;
            for (Object value : s.getJSONArray("pending")) {
                JSONObject job = (JSONObject) value;
                if (platform.equals(job.optString("platform")) && job.optInt("retryAttempt") > 0) { queued = true; break; }
            }
            if (queued) continue;
            JSONObject recovery = recoveries.getJSONObject(platform);
            String reason = workers.get(platform).blocked(day);
            if (!enabled.test(platform) || protectedPause(reason) || reason.isBlank()) {
                recoveries.remove(platform);
                if (enabled.test(platform) && reason.isBlank()) {
                    String slot = "interval".equals(rule.optString("frequencyMode", "continuous"))
                            ? ScheduleRule.currentIntervalSlot(rule, now).start().toLocalDateTime() + "|" + platform + "|interval-" + rule.optInt("intervalMinutes", 60)
                            : now.withMinute(now.getMinute() < 30 ? 0 : 30).withSecond(0).withNano(0).toLocalDateTime() + "|" + platform;
                    boolean completed = false;
                    for (Object value : s.getJSONArray("completed")) if (slot.equals(((JSONObject) value).optString("id"))) completed = true;
                    for (Object value : s.getJSONArray("pending")) if (slot.equals(((JSONObject) value).optString("id"))) completed = true;
                    if (!completed) {
                        JSONArray slots = s.getJSONArray("scheduledSlots");
                        for (int i = slots.length() - 1; i >= 0; i--) if (slot.equals(slots.getString(i))) slots.remove(i);
                    }
                }
            } else {
                JSONObject seed = workers.get(platform).recoverySeed();
                int attempt = recovery.optInt("failedRetries") + 1;
                String root = recovery.getString("root");
                Instant due;
                try { due = Instant.parse(recovery.getString("nextAt")); } catch (RuntimeException e) { due = clock.instant(); }
                if (due.isBefore(clock.instant())) due = clock.instant();
                if (!ScheduleRule.withinWindow(rule, due.atZone(ZONE))) due = clock.instant();
                JSONObject retry = new JSONObject().put("id", root + "|retry-" + attempt).put("retryOf", root).put("retryAttempt", attempt)
                        .put("platform", platform).put("source", seed.optString("source", "search")).put("triggeredAt", clock.instant().toString())
                        .put("notBefore", due.toString()).put("deadline", ScheduleRule.endInstant(rule, now.toLocalDate()).toString());
                JSONObject summary = seed.optJSONObject("outcome") == null ? null : seed.getJSONObject("outcome").optJSONObject("summary");
                if (summary != null && !summary.optString("id").isBlank())
                    retry.put("retryRoundId", summary.getString("id")).put("retryRoundIds", new JSONArray().put(summary.getString("id")));
                if (ContinuousDeliveryPolicy.active(day) && !"interval".equals(rule.optString("frequencyMode", "continuous")))
                    retry.put("continuous", true);
                s.getJSONArray("pending").put(retry);
            }
            repository.event(platform, recovery.optString("root", day), "recovery_state_repaired", "已修复恢复标记与实际队列不一致；人工暂停、平台上限及未知发送锁保持有效");
        }
    }

    private void queueRetry(JSONObject s, JSONObject failed, String day, ZonedDateTime now, JSONObject rule) {
        String platform = failed.getString("platform"), reason = workers.get(platform).blocked(day);
        if (!s.optBoolean("enabled") || !enabled.test(platform) || protectedPause(reason)) return;
        JSONObject recoveries = s.getJSONObject("recoveries"), recovery = recoveries.optJSONObject(platform);
        if (recovery == null) {
            recovery = new JSONObject().put("root", failed.optString("retryOf", failed.getString("id"))).put("notified", false);
            recoveries.put(platform, recovery);
        }
        int attempt = failed.optInt("retryAttempt");
        boolean notify = attempt >= 5 && !recovery.optBoolean("notified");
        if (attempt > 0) {
            repository.event(platform, failed.getString("id"), "retry_failed", "第" + attempt + "次重试失败；10分钟后继续尝试：" + reason);
            if (notify) recovery.put("notified", true);
        }
        JSONArray rounds = new JSONArray(failed.optJSONArray("retryRoundIds") == null ? "[]" : failed.getJSONArray("retryRoundIds").toString());
        JSONObject summary = failed.optJSONObject("outcome") == null ? null : failed.getJSONObject("outcome").optJSONObject("summary");
        if (summary != null && !summary.optString("id").isBlank() && !rounds.toList().contains(summary.getString("id")))
            rounds.put(summary.getString("id"));
        String root = recovery.getString("root"), id = root + "|retry-" + (attempt + 1);
        Instant due = ScheduleRule.alignToWindow(rule, clock.instant().plusSeconds(600));
        LocalDate dueDate = due.atZone(ZONE).toLocalDate();
        JSONObject retry = new JSONObject().put("id", id).put("retryOf", root).put("retryAttempt", attempt + 1).put("platform", platform)
                .put("source", failed.getString("source")).put("triggeredAt", clock.instant().toString()).put("notBefore", due.toString())
                .put("deadline", ScheduleRule.endInstant(rule, dueDate).toString()).put("retryRoundIds", rounds);
        if (!rounds.isEmpty()) retry.put("retryRoundId", rounds.getString(rounds.length() - 1));
        recovery.put("nextAt", due.toString()).put("failedRetries", attempt);
        if (ContinuousDeliveryPolicy.active(day) && !"interval".equals(rule.optString("frequencyMode", "continuous")))
            retry.put("continuous", true);
        s.getJSONArray("pending").put(retry);
        save(s);
        if (notify) repository.event(platform, failed.getString("id"), "retry_exhausted", "连续5次重试仍未恢复；仍将每隔10分钟尝试。原因：" + reason);
        repository.event(platform, id, "retry_started", "已安排第" + (attempt + 1) + "次重试，10分钟后执行；未确认发送不重复投递");
    }

    public synchronized void cancelRecovery(String platform) {
        JSONObject s = state();
        s.getJSONObject("recoveries").remove(platform);
        JSONArray pending = s.getJSONArray("pending");
        for (int i = pending.length() - 1; i >= 0; i--)
            if (pending.getJSONObject(i).getString("platform").equals(platform) && pending.getJSONObject(i).optInt("retryAttempt") > 0)
                pending.remove(i);
        save(s);
    }

    public synchronized void pausePlatform(String platform) {
        workers.get(platform).stop();
        JSONObject s = state();
        s.getJSONObject("recoveries").remove(platform);
        JSONArray pending = s.getJSONArray("pending");
        for (int i = pending.length() - 1; i >= 0; i--)
            if (pending.getJSONObject(i).getString("platform").equals(platform)) pending.remove(i);
        save(s);
    }

    /** Reserve a short control/launch operation under the same capacity lock as scheduled starts. */
    public synchronized void control(String platform, Runnable launch) {
        JSONObject s = state(), active = s.getJSONObject("active");
        if (active.has(platform) || workers.get(platform).running()) throw new IllegalStateException("该平台正在运行");
        for (Object item : s.getJSONArray("pending"))
            if (((JSONObject) item).getString("platform").equals(platform) && ((JSONObject) item).optInt("retryAttempt") == 0)
                throw new IllegalStateException("该平台正在排队，请先暂停排队任务");
        long occupied = workers.entrySet().stream().filter(e -> active.has(e.getKey()) || e.getValue().running()).count();
        if (occupied >= 3) throw new IllegalStateException("已有三个平台运行，请稍后操作");
        launch.run();
    }
}
