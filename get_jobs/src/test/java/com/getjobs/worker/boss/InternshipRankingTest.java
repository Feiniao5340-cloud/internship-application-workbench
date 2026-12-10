package com.getjobs.worker.boss;
import org.json.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InternshipRankingTest {
    @Test void halfHourRoundStopsNewCollectionAndSendingAtMinuteTwentyEight(){
        var start=java.time.Instant.parse("2026-10-29T23:00:00Z");var deadline=start.plusSeconds(1800);
        runner.clock=java.time.Clock.fixed(start,java.time.ZoneOffset.UTC);
        assertThrows(IllegalStateException.class,()->runner.startConfiguredRound(settings,"timing",deadline));
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"scheduledDeadline",deadline);
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"scheduledSlot","timing");
        runner.clock=java.time.Clock.fixed(start.plusSeconds(1679),java.time.ZoneOffset.UTC);assertFalse(runner.collectionEnded());assertFalse(runner.sendWindowEnded());
        runner.clock=java.time.Clock.fixed(start.plusSeconds(1680),java.time.ZoneOffset.UTC);assertTrue(runner.collectionEnded());assertTrue(runner.sendWindowEnded());
    }
    @Test void sharedTargetFinishesAnInFlightSendThenStopsWithoutUserPause() {
        var gate=mock(InternshipRunner.DeliveryGate.class);when(gate.dailyTargetExceeded()).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"deliveryGate",gate);
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"scheduledSlot","continuous");
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"deliveryInFlight",true);
        assertFalse(runner.shouldStop());
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"deliveryInFlight",false);
        assertTrue(runner.shouldStop());
        assertEquals(true,org.springframework.test.util.ReflectionTestUtils.getField(runner,"scheduledDeadlineReached"));
        assertTrue(String.valueOf(runner.status().get("progress")).contains("超过200份"));
    }
    @TempDir Path directory;
    InternshipStore store;InternshipRunner runner;JSONObject settings;String round;
    @BeforeEach void setup() {
        store=new InternshipStore(directory);settings=InternshipPolicy.defaults().put("confirmed",true).put("resumeText","产品需求分析和PRD经历")
                .put("targetDirections","产品实习").put("greeting","你好").put("mode","auto").put("minDailySalary",200).put("maxSend",2);
        store.saveSettings(settings);settings.put("intervalSeconds",0);round=store.beginRound(10);
        runner=spy(new InternshipRunner(store,null,null,null,null,null));
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"sendingEnabled",true);
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"scheduledAutoReview",true);
    }
    void candidate(String id,String decision,int score,double confidence,String salary) {
        var job=new JSONObject().put("title","产品实习生").put("company","测试公司").put("url","https://www.zhipin.com/job_detail/"+id+".html")
                .put("jd","产品需求分析和PRD，招聘实习生").put("salary",salary).put("city","上海");
        var result=new JSONObject().put("decision",decision).put("matchScore",score).put("confidence",confidence).put("reason","产品经历匹配");
        store.save(id,new JSONObject().put("job",job).put("result",result).put("status","screened").put("approved",false)
                .put("roundId",round).put("settingsHash",InternshipPolicy.fingerprint(settings)));
    }
    @Test void onlyExplicitBenchmarkCanSendOutsideNormalHours() {
        runner.clock=java.time.Clock.fixed(java.time.Instant.parse("2026-10-29T15:00:00Z"),java.time.ZoneOffset.UTC);
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"scheduledSlot","test-slot");
        assertTrue(runner.sendWindowEnded());
        org.springframework.test.util.ReflectionTestUtils.setField(runner,"oneOffBenchmark",true);
        assertFalse(runner.sendWindowEnded());
        assertThrows(IllegalArgumentException.class,()->InternshipPolicy.validateSettings(new JSONObject(settings.toString()).put("intervalSeconds",10).put("maxSend",500)));
        assertDoesNotThrow(()->InternshipPolicy.validateSettings(new JSONObject(settings.toString()).put("intervalSeconds",10).put("maxSend",500).put("oneOffBenchmark",true)));
    }
    @Test void directDeliverySendsImmediatelyAndSharesOneRoundBudgetAcrossCalls() {
        settings.put("directDelivery",true).put("maxSend",1).put("continuousDelivery",true);
        candidate("early","apply",20,0.9,"300元/天");
        List<String> sent=new ArrayList<>();
        doAnswer(call->{String id=call.getArgument(1);sent.add(id);store.save(id,store.get(id).put("status","complete"));return true;}).when(runner).sendCandidate(any(),anyString(),any(),any());
        runner.rankAndDeliver(settings,round,null);
        candidate("later","review",99,0.9,"300元/天");
        runner.rankAndDeliver(settings,round,null);
        assertEquals(List.of("early"),sent);assertTrue(runner.collectionEnded());assertFalse(runner.shouldStop());
    }
    @Test void highestFitUsesLimitedSlotsAcrossApplyAndAuthorizedReviewAndIgnoresHardFailures() {
        candidate("early-low","apply",40,0.99,"300元/天");candidate("best","review",95,0.8,"300元/天");
        candidate("second","apply",90,0.95,"300元/天");candidate("blocked","review",99,1,"150-200元/天");candidate("rejected","skip",100,1,"300元/天");
        List<String> sent=new ArrayList<>();
        doAnswer(call->{String id=call.getArgument(1);sent.add(id);var entry=store.get(id).put("status","complete");store.save(id,entry);return true;})
                .when(runner).sendCandidate(any(),anyString(),any(),any());
        runner.rankAndDeliver(settings,round,null);
        assertEquals(List.of("best","second"),sent,"投递限额必须给高匹配候选，而非采集顺序或置信度");
        assertEquals("screened",store.get("early-low").getString("status"));
        assertEquals(5,store.get("rejected").getInt("matchRank"));
        assertEquals("scheduled-user-authorization",store.get("best").getJSONObject("humanReview").getString("origin"));
    }
    @Test void scanOnlyStillRanksAndNeverSends() {
        candidate("low","apply",40,0.99,"300元/天");candidate("high","apply",95,0.9,"300元/天");
        runner.rankAndDeliver(settings.put("mode","scan"),round,null);
        assertEquals(1,store.get("high").getInt("matchRank"));verify(runner,never()).sendCandidate(any(),anyString(),any(),any());
    }
    @Test void partialCandidatesStayLockedAndDoNotStopOtherCandidates() {
        candidate("low","apply",40,0.99,"300元/天");candidate("high","apply",95,0.9,"300元/天");
        List<String> sent=new ArrayList<>();doAnswer(call->{String id=call.getArgument(1);sent.add(id);store.save(id,store.get(id).put("status","image_attempted"));return false;})
                .when(runner).sendCandidate(any(),anyString(),any(),any());
        runner.rankAndDeliver(settings,round,null);assertEquals(List.of("high","low"),sent);assertFalse(runner.shouldStop());
        assertTrue(store.blocksRetry(store.get("high")));assertTrue(store.blocksRetry(store.get("low")));
    }
    @Test void uncertainNativeExceptionDoesNotBlockNextJobOrReplayUnknownJob() {
        candidate("high","apply",95,0.9,"300元/天");candidate("low","apply",70,0.9,"300元/天");
        List<String> sent=new ArrayList<>();doAnswer(call->{String id=call.getArgument(1);sent.add(id);
            store.save(id,store.get(id).put("status",id.equals("high")?"native_attempted":"complete"));
            if(id.equals("high"))throw new IllegalStateException("实习僧投递未确认，禁止盲目重试");return true;
        }).when(runner).sendCandidate(any(),anyString(),any(),any());
        runner.rankAndDeliver(settings,round,null);assertEquals(List.of("high","low"),sent);assertFalse(runner.shouldStop());
        runner.rankAndDeliver(settings,round,null);assertEquals(List.of("high","low"),sent);
    }
    @Test void uncertainAttemptConsumesSendBudgetAndSecurityErrorsStillStopPlatform() {
        candidate("high","apply",95,0.9,"300元/天");candidate("low","apply",70,0.9,"300元/天");
        doAnswer(call->{String id=call.getArgument(1);store.save(id,store.get(id).put("status","native_attempted"));
            throw new IllegalStateException("实习僧投递未确认");
        }).when(runner).sendCandidate(any(),anyString(),any(),any());
        runner.rankAndDeliver(settings.put("maxSend",1),round,null);
        verify(runner,never()).sendCandidate(any(),eq("low"),any(),any());
        assertFalse(InternshipRunner.jobLocalUncertainty(store.get("high"),"网站要求安全验证，未提交"));
        assertFalse(InternshipRunner.jobLocalUncertainty(store.get("high"),"今日投递上限"));
        assertFalse(InternshipRunner.jobLocalUncertainty(store.get("high"),"Target page, context or browser has been closed"));
    }
    @Test void invalidEvidenceIsModelFailureRatherThanAutoAuthorizedReview() {
        var fixture=new InternshipFlowTest();var c=fixture.profile();var j=fixture.job();
        var invalid=fixture.answer("review").put("jdEvidence",new org.json.JSONArray().put("伪造的非原文引用"));
        assertTrue(InternshipPolicy.evaluate(c,j,invalid.toString()).getBoolean("pendingModel"));
    }
    @Test void missingOrOutOfRangeScoreCannotBecomeAutoConfirmedCandidate() {
        var fixture=new InternshipFlowTest();var c=fixture.profile();var j=fixture.job();
        for(Object value:List.of(-1,101,80.5,"invalid"))assertTrue(InternshipPolicy.evaluate(c,j,fixture.answer("apply").put("matchScore",value).toString()).getBoolean("pendingModel"));
        var missing=fixture.answer("apply");missing.remove("matchScore");assertTrue(InternshipPolicy.evaluate(c,j,missing.toString()).getBoolean("pendingModel"));
        assertTrue(InternshipModel.schema().getJSONArray("required").toList().contains("matchScore"));
    }
}
