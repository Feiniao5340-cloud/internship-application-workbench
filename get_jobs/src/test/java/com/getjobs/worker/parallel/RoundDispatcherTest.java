package com.getjobs.worker.parallel;

import org.json.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RoundDispatcherTest {
    @Test void threeRemainingPlatformsStartTogetherAtEveryHalfHourWithThirtyMinuteDeadlines(){
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),Platforms::available);time("2026-10-20T07:00:00");dispatcher.tick();
        assertEquals(Set.of("boss","shixiseng","zhilian"),dispatcher.state().getJSONObject("active").keySet());assertTrue(dispatcher.state().getJSONArray("pending").isEmpty());
        for(String p:List.of("boss","shixiseng","zhilian"))assertEquals("2026-10-19T23:30:00Z",workers.get(p).starts.getFirst().getString("deadline"));
        workers.values().forEach(w->w.busy=false);time("2026-10-20T07:29:00");dispatcher.tick();time("2026-10-20T07:30:00");dispatcher.tick();
        for(String p:List.of("boss","shixiseng","zhilian")){assertEquals(2,workers.get(p).starts.size());assertEquals("search",workers.get(p).starts.getLast().getString("source"));assertEquals("2026-10-20T00:00:00Z",workers.get(p).starts.getLast().getString("deadline"));}
        assertTrue(workers.get("job51").starts.isEmpty());assertTrue(workers.get("lagou").starts.isEmpty());
    }
    @TempDir Path directory;
    ParallelRepository repo;
    RoundDispatcher dispatcher;
    Map<String,Fake> workers;
    static class Fake implements RoundDispatcher.Worker {
        boolean busy,failStart,failOutcome;String blocked="";List<JSONObject> starts=new ArrayList<>();
        public boolean running(){return busy;}public String blocked(String day){return blocked;}
        public void start(JSONObject job){if(failStart)throw new IllegalStateException("该平台登录失效");busy=true;starts.add(new JSONObject(job.toString()));}
        public void stop(){busy=false;}public JSONObject outcome(JSONObject job){return new JSONObject().put("failed",failOutcome);}
    }
    @BeforeEach void setup(){repo=new ParallelRepository(directory.resolve("s.db"));repo.document("_global","schedule_config",ScheduleRule.defaults().put("frequencyMode","interval").put("intervalMinutes",30));workers=new LinkedHashMap<>();Map<String,RoundDispatcher.Worker> generic=new LinkedHashMap<>();for(String p:Platforms.IDS){Fake w=new Fake();workers.put(p,w);generic.put(p,w);}dispatcher=new RoundDispatcher(repo,generic,p->true);time("2026-10-20T07:00:00");dispatcher.setEnabled(true);}
    void time(String value){dispatcher.clock=Clock.fixed(LocalDateTime.parse(value).atZone(RoundDispatcher.ZONE).toInstant(),ZoneOffset.UTC);}
    @Test void retriesEveryTenMinutesAndReportsOnlyAfterFiveFailuresThenRecovers() {
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("boss"));time("2026-10-20T07:00:00");dispatcher.setEnabled(true);
        List<String> notices=new ArrayList<>();repo.onEvent(e->notices.add(e.getString("type")));
        dispatcher.tick();Fake w=workers.get("boss");w.failOutcome=true;w.blocked="模型网络连接中断";w.busy=false;
        time("2026-10-20T07:02:00");dispatcher.tick();assertEquals(1,w.starts.size());assertTrue(notices.isEmpty());
        time("2026-10-20T07:11:59");dispatcher.tick();assertEquals(1,w.starts.size());
        LocalDateTime due=LocalDateTime.parse("2026-10-20T07:12:00");
        for(int n=1;n<=6;n++) {
            time(due.toString());dispatcher.tick();assertEquals(n+1,w.starts.size());assertEquals(n,w.starts.getLast().getInt("retryAttempt"));
            w.busy=false;time(due.plusMinutes(1).toString());dispatcher.tick();
            assertEquals(n<5?0:1,notices.size());
            if(n==5){dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("boss"));time(due.plusMinutes(1).toString());dispatcher.tick();assertEquals(1,notices.size());}
            due=due.plusMinutes(11);
        }
        assertEquals("retry_exhausted",notices.getFirst());
        time(due.toString());dispatcher.tick();w.failOutcome=false;w.blocked="";w.busy=false;
        time(due.plusMinutes(1).toString());dispatcher.tick();assertFalse(dispatcher.state().getJSONObject("recoveries").has("boss"));
        assertEquals(List.of("retry_exhausted","retry_recovered"),notices);
    }
    @Test void delayedRecoverySurvivesRestartAndDoesNotRunAfterSeventeen() {
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("boss"));time("2026-10-20T16:30:00");dispatcher.setEnabled(true);dispatcher.tick();
        Fake w=workers.get("boss");w.failOutcome=true;w.blocked="模型调用失败";w.busy=false;time("2026-10-20T16:55:00");dispatcher.tick();
        assertEquals("2026-10-20T23:00:00Z",dispatcher.state().getJSONArray("pending").getJSONObject(0).getString("notBefore"));
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("boss"));time("2026-10-20T17:10:00");dispatcher.tick();assertEquals(1,w.starts.size());
        time("2026-10-21T07:00:00");dispatcher.tick();assertEquals(2,w.starts.size());assertEquals(1,w.starts.getLast().getInt("retryAttempt"));
    }
    @Test void explicitPlatformPauseCancelsPendingRecovery() {
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("boss"));time("2026-10-20T07:00:00");dispatcher.setEnabled(true);dispatcher.tick();
        Fake w=workers.get("boss");w.failOutcome=true;w.blocked="模型失败";w.busy=false;dispatcher.tick();dispatcher.pausePlatform("boss");w.blocked="用户手动暂停";
        time("2026-10-20T07:20:00");dispatcher.tick();assertEquals(1,w.starts.size());assertTrue(dispatcher.state().getJSONObject("recoveries").isEmpty());
    }
    @Test void quotaAndManualPauseNeverAutoRetry() {
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("boss"));time("2026-10-20T07:00:00");dispatcher.setEnabled(true);dispatcher.tick();
        Fake w=workers.get("boss");w.failOutcome=true;w.blocked="该平台今日已达到上限";w.busy=false;dispatcher.tick();assertEquals(1,w.starts.size());
        time("2026-10-20T07:30:00");w.blocked="";dispatcher.tick();w.blocked="用户手动暂停";w.busy=false;dispatcher.tick();assertEquals(2,w.starts.size());
    }
    @Test void fourActivePlatformsStartAtSevenExactlyOnceAfterAnIdleRestartAndRepeatNextDay() {
        var enabled=new HashSet<>(List.of("boss","shixiseng","zhilian","job51"));
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),enabled::contains);
        time("2026-10-22T06:59:59");dispatcher.setEnabled(true);dispatcher.tick();assertTrue(dispatcher.state().getJSONObject("active").isEmpty());
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),enabled::contains);time("2026-10-22T07:00:00");dispatcher.tick();dispatcher.tick();
        assertTrue(dispatcher.state().getBoolean("enabled"));assertEquals(3,dispatcher.state().getJSONObject("active").length());assertEquals(1,dispatcher.state().getJSONArray("pending").length());
        assertTrue(workers.get("lagou").starts.isEmpty());assertEquals(3,workers.values().stream().mapToInt(w->w.starts.size()).sum());
        workers.values().forEach(w->w.busy=false);dispatcher.tick();workers.values().forEach(w->w.busy=false);dispatcher.tick();
        assertEquals(4,workers.values().stream().mapToInt(w->w.starts.size()).sum());
        time("2026-10-23T06:59:59");dispatcher.tick();assertTrue(dispatcher.state().getJSONObject("active").isEmpty());
        time("2026-10-23T07:00:00");dispatcher.tick();assertEquals(3,dispatcher.state().getJSONObject("active").length());assertEquals(1,dispatcher.state().getJSONArray("pending").length());
    }
    @Test void fivePlatformsRunThreeAtOnceAndDrainWithoutOverlappingOnePlatform() {
        dispatcher.tick();assertEquals(3,dispatcher.state().getJSONObject("active").length());assertEquals(2,dispatcher.state().getJSONArray("pending").length());
        dispatcher.tick();assertEquals(3,workers.values().stream().filter(w->w.busy).count());
        workers.get("boss").busy=false;dispatcher.tick();assertTrue(workers.get("job51").busy);assertEquals(3,dispatcher.state().getJSONObject("active").length());
        workers.get("shixiseng").busy=false;dispatcher.tick();assertTrue(workers.get("lagou").busy);assertEquals(0,dispatcher.state().getJSONArray("pending").length());
    }
    @Test void halfHourChangesSourceAndRotatesLaunchOrder() {
        dispatcher.tick();workers.values().forEach(w->w.busy=false);dispatcher.tick();workers.values().forEach(w->w.busy=false);dispatcher.tick();
        time("2026-10-20T07:30:00");dispatcher.tick();
        assertEquals("search",dispatcher.state().getJSONObject("active").getJSONObject("shixiseng").getString("source"));
        assertFalse(dispatcher.state().getJSONObject("active").has("boss"));
    }
    @Test void onePlatformFailureOrQuotaNeverBlocksOthers() {
        workers.get("boss").failStart=true;workers.get("shixiseng").blocked="今日上限";dispatcher.tick();
        assertTrue(workers.get("zhilian").busy);assertTrue(workers.get("job51").busy);assertTrue(workers.get("lagou").busy);
        assertEquals(2,repo.events().length());assertEquals("2026-10-20",repo.document("boss","config").getString("holdDate"));
    }
    @Test void expiredQueuedTasksAreReportedAndNeverReplayed() {
        dispatcher.tick();time("2026-10-20T07:30:00");dispatcher.tick();
        int expired=0;for(Object item:dispatcher.state().getJSONArray("completed"))if(((JSONObject)item).optString("status").equals("expired"))expired++;
        assertEquals(2,expired);assertEquals(2,repo.events().length());
    }
    @Test void dailyCutoffDoesNotNotifyAsFailureAndDoesNotStartSeventeenSlot() {
        time("2026-10-20T16:30:00");dispatcher.tick();time("2026-10-20T17:00:00");dispatcher.tick();
        assertTrue(dispatcher.state().getJSONArray("pending").isEmpty());assertTrue(repo.events().isEmpty());
        assertEquals(5,dispatcher.state().getJSONArray("scheduledSlots").length());
    }
    @Test void manualReadOnlyValidationWorksDuringNightWindowEvenWithAutomaticScheduleOff() {
        dispatcher.setEnabled(false);time("2026-10-19T23:30:00");dispatcher.enqueueManual("zhilian","search");dispatcher.tick();
        assertTrue(workers.get("zhilian").busy);assertEquals(1,dispatcher.state().getJSONObject("active").length());
    }
    @Test void unexpectedRestartRecordsInterruptedRoundAndDoesNotRepeatIt() {
        dispatcher.tick();var restarted=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->false);
        workers.values().forEach(w->w.busy=false);restarted.clock=dispatcher.clock;restarted.setEnabled(false);restarted.tick();
        assertTrue(restarted.state().getJSONObject("active").isEmpty());assertEquals(3,repo.events().length());
    }
    @Test void platformPauseRemovesOnlyItsWaitingTask() {
        dispatcher.tick();dispatcher.pausePlatform("lagou");assertEquals(1,dispatcher.state().getJSONArray("pending").length());assertTrue(workers.get("boss").busy);
    }
    @Test void workersUseTheRemainingHalfHourWithoutOverlappingSlots() {
        dispatcher.tick();assertEquals("2026-10-19T23:30:00Z",dispatcher.state().getJSONObject("active").getJSONObject("boss").getString("deadline"));
        time("2026-10-20T07:14:00");workers.values().forEach(w->w.busy=false);dispatcher.tick();
        assertEquals("2026-10-19T23:30:00Z",dispatcher.state().getJSONObject("active").getJSONObject("lagou").getString("deadline"));
        assertEquals(2,dispatcher.state().getJSONObject("active").length());
    }
    @Test void manualControlsSharePlatformCapacityAndCannotRaceQueuedRound() {
        dispatcher.tick();assertThrows(IllegalStateException.class,()->dispatcher.control("lagou",()->workers.get("lagou").busy=true));
        dispatcher.pausePlatform("lagou");assertThrows(IllegalStateException.class,()->dispatcher.control("lagou",()->workers.get("lagou").busy=true));
        workers.get("boss").busy=false;dispatcher.tick();assertEquals(3,dispatcher.state().getJSONObject("active").length());
        workers.get("zhilian").busy=false;dispatcher.tick();dispatcher.control("lagou",()->workers.get("lagou").busy=true);
        assertEquals(3,workers.values().stream().filter(w->w.busy).count());assertThrows(IllegalStateException.class,()->dispatcher.control("lagou",()->{}));
    }
    @Test void disablingAPlatformAfterItQueuedPreventsItsNextStart() {
        Set<String> enabled=new HashSet<>(Platforms.IDS);dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),enabled::contains);time("2026-10-20T07:00:00");dispatcher.setEnabled(true);dispatcher.tick();
        enabled.remove("lagou");workers.get("boss").busy=false;dispatcher.tick();workers.get("shixiseng").busy=false;dispatcher.tick();
        assertTrue(workers.get("lagou").starts.isEmpty());assertTrue(dispatcher.state().getJSONArray("pending").isEmpty());assertTrue(repo.events().isEmpty());
    }
    void orphan(String platform,int failures) {
        JSONObject s=dispatcher.state();s.getJSONObject("recoveries").put(platform,new JSONObject().put("root","old-root").put("failedRetries",failures)
                .put("notified",failures>=5).put("nextAt","2026-10-19T06:00:00Z"));
        s.getJSONArray("scheduledSlots").put("2026-10-20T07:00|"+platform+"|interval-30");repo.document("_global","dispatch",s);
    }
    @Test void orphanRecoveryCannotSuppressEnabledHealthyPlatformAfterRestart() {
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("zhilian"));time("2026-10-20T07:00:00");orphan("zhilian",0);
        dispatcher.tick();assertEquals(1,workers.get("zhilian").starts.size());assertEquals("recommend",workers.get("zhilian").starts.getFirst().getString("source"));
        assertFalse(dispatcher.state().getJSONObject("recoveries").has("zhilian"));dispatcher.tick();assertEquals(1,workers.get("zhilian").starts.size());
    }
    @Test void orphanTechnicalFailureRebuildsExactlyOneRetryWithoutResettingFailureNotification() {
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("zhilian"));time("2026-10-20T07:00:00");orphan("zhilian",5);workers.get("zhilian").blocked="模型网络连接中断";
        dispatcher.tick();assertEquals(1,workers.get("zhilian").starts.size());assertEquals(6,workers.get("zhilian").starts.getFirst().getInt("retryAttempt"));
        assertTrue(dispatcher.state().getJSONObject("recoveries").getJSONObject("zhilian").getBoolean("notified"));dispatcher.tick();assertEquals(1,workers.get("zhilian").starts.size());
    }
    @Test void orphanRepairDoesNotDuplicateAnAlreadyQueuedNormalSlot() {
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("zhilian"));time("2026-10-20T07:00:00");orphan("zhilian",0);
        var s=dispatcher.state();s.getJSONArray("pending").put(new JSONObject().put("id","2026-10-20T07:00|zhilian|interval-30").put("platform","zhilian").put("source","recommend")
                .put("deadline","2026-10-19T23:30:00Z").put("triggeredAt","2026-10-19T23:00:00Z"));repo.document("_global","dispatch",s);
        dispatcher.tick();workers.get("zhilian").busy=false;dispatcher.tick();assertEquals(1,workers.get("zhilian").starts.size());assertTrue(dispatcher.state().getJSONArray("pending").isEmpty());
    }
    @Test void orphanRepairNeverResumesManualPauseOrQuotaAndNeverRunsAfterSeventeen() {
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),p->p.equals("zhilian"));time("2026-10-20T07:00:00");orphan("zhilian",5);workers.get("zhilian").blocked="用户手动暂停";
        dispatcher.tick();assertTrue(workers.get("zhilian").starts.isEmpty());assertFalse(dispatcher.state().getJSONObject("recoveries").has("zhilian"));
        workers.get("zhilian").blocked="今日上限";orphan("zhilian",5);dispatcher.tick();assertTrue(workers.get("zhilian").starts.isEmpty());
        workers.get("zhilian").blocked="";orphan("zhilian",0);time("2026-10-20T17:00:00");dispatcher.tick();assertTrue(workers.get("zhilian").starts.isEmpty());
    }
    @Test void continuousWorkersAreIndependentAndBossTakesCooldownWithoutDelayingOtherPlatforms() {
        repo.document("_global","schedule_config",ScheduleRule.defaults().put("frequencyMode","continuous"));
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),Platforms::available);time("2026-11-01T07:00:00");dispatcher.tick();
        workers.get("boss").busy=false;workers.get("zhilian").busy=false;time("2026-11-01T07:03:00");dispatcher.tick();
        assertEquals(1,workers.get("boss").starts.size());assertEquals("search",workers.get("zhilian").starts.getLast().getString("source"));
        assertEquals(1,workers.get("shixiseng").starts.size());
        time("2026-11-01T07:12:59");dispatcher.tick();assertEquals(1,workers.get("boss").starts.size());
        time("2026-11-01T07:13:00");dispatcher.tick();assertEquals("search",workers.get("boss").starts.getLast().getString("source"));
        dispatcher.tick();assertEquals(2,workers.get("boss").starts.size());
    }
    @Test void sharedTargetDoesNotDividePlatformsAndStopsOnlyAboveTwoHundred() {
        repo.document("_global","schedule_config",ScheduleRule.defaults().put("frequencyMode","continuous"));
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),Platforms::available);time("2026-11-01T07:00:00");
        for(int i=0;i<200;i++){repo.claim("boss","default","target-"+i,"2026-11-01");repo.finishClaim("boss","default","target-"+i,"2026-11-01","complete");}
        dispatcher.tick();assertEquals(3,dispatcher.state().getJSONObject("active").length());
        workers.get("boss").busy=false;dispatcher.tick();time("2026-11-01T07:10:00");dispatcher.tick();assertEquals(2,workers.get("boss").starts.size());
        repo.claim("zhilian","default","over-target","2026-11-01");repo.finishClaim("zhilian","default","over-target","2026-11-01","complete");
        workers.values().forEach(w->w.busy=false);dispatcher.tick();assertTrue(dispatcher.state().getJSONObject("active").isEmpty());
        assertEquals(2,workers.get("boss").starts.size());assertTrue(repo.document("boss","config").optString("holdReason").isBlank());
        time("2026-11-02T07:00:00");dispatcher.tick();assertEquals(3,dispatcher.state().getJSONObject("active").length());
        assertEquals("recommend",workers.get("boss").starts.getLast().getString("source"));
    }
    @Test void continuousModeRetainsTechnicalRetryAndProtectedPauseRules() {
        repo.document("_global","schedule_config",ScheduleRule.defaults().put("frequencyMode","continuous"));
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),Platforms::available);time("2026-11-01T07:00:00");dispatcher.tick();
        Fake w=workers.get("boss");w.busy=false;w.failOutcome=true;w.blocked="模型网络错误";time("2026-11-01T07:01:00");dispatcher.tick();
        assertEquals(1,w.starts.size());assertTrue(dispatcher.state().getJSONObject("recoveries").has("boss"));
        workers.get("zhilian").busy=false;dispatcher.tick();assertEquals("search",workers.get("zhilian").starts.getLast().getString("source"));
        time("2026-11-01T07:11:00");dispatcher.tick();assertEquals(2,w.starts.size());assertEquals(1,w.starts.getLast().getInt("retryAttempt"));
        workers.values().forEach(x->x.busy=false);time("2026-11-01T17:00:00");dispatcher.tick();assertTrue(dispatcher.state().getJSONObject("active").isEmpty());
    }

    @Test void continuousRestartPreservesAlternationWithoutLaunchingDuplicateWorkers() {
        repo.document("_global","schedule_config",ScheduleRule.defaults().put("frequencyMode","continuous"));
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),Platforms::available);time("2026-11-01T07:00:00");dispatcher.tick();
        workers.get("zhilian").busy=false;dispatcher.tick();assertEquals("search",workers.get("zhilian").starts.getLast().getString("source"));
        dispatcher=new RoundDispatcher(repo,new LinkedHashMap<>(workers),Platforms::available);time("2026-11-01T07:05:00");dispatcher.tick();assertEquals(2,workers.get("zhilian").starts.size());
        workers.get("zhilian").busy=false;dispatcher.tick();assertEquals("recommend",workers.get("zhilian").starts.getLast().getString("source"));
    }

}
