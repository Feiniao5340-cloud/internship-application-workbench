package com.getjobs.worker.boss;
import org.json.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.time.*;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
class InternshipReadCacheTest {
 @Test void onlyNewAppliedStateOrNewNoticeCanConfirmCurrentSubmission(){
  assertTrue(InternshipShixiseng.freshReceipt(0,1,0,0));
  assertFalse(InternshipShixiseng.freshReceipt(1,1,0,0));
  assertTrue(InternshipShixiseng.freshReceipt(1,1,0,1));
  assertFalse(InternshipShixiseng.freshReceipt(0,0,0,1));
 }
 @TempDir Path dir;
 @Test void rejectedCacheExpiresOnTimeDaySettingsAndVisibleListingChange(){
  var store=new InternshipStore(dir);Instant now=Instant.parse("2026-11-03T01:00:00Z");store.clock=Clock.fixed(now,ZoneOffset.UTC);
  var settings=InternshipPolicy.defaults();store.beginRound(300);
  var job=new JSONObject().put("title","产品实习生").put("salary","100元/天").put("city","上海");
  var entry=new JSONObject().put("job",job).put("status","screened").put("settingsHash",InternshipPolicy.fingerprint(settings)).put("jdHash","h").put("result",new JSONObject().put("decision","skip"));store.save("j",entry);
  assertTrue(store.reuseRejected("j",settings,job));assertEquals(1,store.roundSummary().getInt("cacheHits"));
  store.rememberListingCard("title salary100", "j");assertTrue(store.reuseListingCard("title salary100",settings));assertFalse(store.reuseListingCard("title salary300",settings));
  assertFalse(store.reuseRejected("j",settings,new JSONObject(job.toString()).put("salary","300元/天")));
  assertFalse(store.reuseRejected("j",new JSONObject(settings.toString()).put("minDailySalary",300),job));
  store.clock=Clock.fixed(now.plusSeconds(7201),ZoneOffset.UTC);assertFalse(store.reuseRejected("j",settings,job));
  store.clock=Clock.fixed(now.plusSeconds(86400),ZoneOffset.UTC);assertFalse(store.reuseRejected("j",settings,job));
 }
 @Test void eligibleAndUnknownJobsAreNeverDiscardedAsRejectedCache(){
  var store=new InternshipStore(dir);var c=InternshipPolicy.defaults();
  for(String decision:new String[]{"apply","review"}){store.save("j",new JSONObject().put("result",new JSONObject().put("decision",decision)).put("settingsHash",InternshipPolicy.fingerprint(c)));assertFalse(store.reuseRejected("j",c,new JSONObject()));}
 }
 @Test void pageCursorPersistsAcrossRoundsAndResetsNextDay(){
  var store=new InternshipStore(dir);Instant now=Instant.parse("2026-11-03T01:00:00Z");store.clock=Clock.fixed(now,ZoneOffset.UTC);var c=InternshipPolicy.defaults();
  assertEquals(1,store.listingPage("source",c));store.advanceListing("source",c,4);store.beginRound(300);assertEquals(4,store.listingPage("source",c));
  store.clock=Clock.fixed(now.plusSeconds(86400),ZoneOffset.UTC);assertEquals(1,store.listingPage("source",c));
 }
 @Test void missingPeriodAndNegotiableAreHardSkipsEvenWhenModelWouldApprove(){
  var c=InternshipPolicy.defaults().put("confirmed",true).put("resumeText","测试").put("minDailySalary",200);
  for(String salary:new String[]{"4000–8000元","面议","薪资面议（约200元/天）",""})assertEquals("skip",InternshipPolicy.evaluate(c,new JSONObject().put("title","产品实习生").put("jd","测试岗位职责").put("salary",salary),"{}").getString("decision"));
 }
 @Test void salaryUnitsRequireActualAdjacentEvidenceAndNeverInferFromJdOrOtherAmount(){
  assertEquals("200-300元/天",InternshipSalaryEvidence.resolve("200-300元","200-300元 / 天","").getString("resolved"));
  assertEquals("面议",InternshipSalaryEvidence.resolve("面议","200元/天","").getString("resolved"));
  assertEquals("4000-8000元",InternshipSalaryEvidence.resolve("4000-8000元","","薪资200元/天").getString("resolved"));
  assertEquals("200元",InternshipSalaryEvidence.resolve("200元","1200元/天","").getString("resolved"));
 }
}
