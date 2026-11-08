package com.getjobs.worker.boss;
import java.time.*;
import org.json.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class BossTrafficPolicyTest {
    @Test void minimumIntervalsSurvivePersistedStateAndDoNotInventWebsiteSafetyGuarantees(){
        Instant now=Instant.parse("2026-11-02T01:00:00Z");var s=new JSONObject();
        BossTrafficPolicy.record(s,"list",now);BossTrafficPolicy.record(s,"detail",now);
        s=new JSONObject(s.toString());assertEquals(now.plusSeconds(60),BossTrafficPolicy.next(s,"list",now));
        assertEquals(now.plusSeconds(10),BossTrafficPolicy.next(s,"detail",now));
    }
    @Test void rollingHourCapsAttemptsAndExpiresWithoutAnySharedGoalReservation(){
        Instant now=Instant.parse("2026-11-02T01:00:00Z");var s=new JSONObject();
        for(int i=0;i<40;i++)BossTrafficPolicy.record(s,"send",now.plusSeconds(i*90));
        assertEquals(now.plusSeconds(3600),BossTrafficPolicy.next(s,"send",now.plusSeconds(3510)));
        assertEquals(now.plusSeconds(3600),BossTrafficPolicy.next(s,"send",now.plusSeconds(3600)));
    }
    @Test void restrictionRecognitionIncludes403AndFrequencyWarnings(){
        assertTrue(BossTrafficPolicy.restricted("https://www.zhipin.com/web/passport/zp/403.html",""));
        assertTrue(BossTrafficPolicy.restricted("","操作频繁，请稍后再试"));assertFalse(BossTrafficPolicy.restricted("","普通岗位内容"));
    }
}
