package com.getjobs.worker.boss;

import com.getjobs.worker.parallel.*;
import org.json.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.*;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class JobTypeModeTest {
    @TempDir Path directory;

    private JSONObject baseProfile(String jobType) {
        return InternshipPolicy.defaults()
                .put("jobType", jobType)
                .put("confirmed", true)
                .put("resumeText", "拥有产品需求分析与项目落地经历，熟悉跨团队协作与数据分析。")
                .put("targetDirections", "AI产品经理")
                .put("cities", new JSONArray().put("北京"));
    }

    private JSONObject fullTimeJob(String title, String salary, String experience, String jd) {
        return new JSONObject()
                .put("title", title)
                .put("company", "测试科技")
                .put("city", "北京")
                .put("salary", salary)
                .put("experience", experience)
                .put("jd", jd);
    }

    private String applyAnswer(String jdQuote) {
        return new JSONObject()
                .put("decision", "apply")
                .put("category", "AI产品")
                .put("confidence", 0.92)
                .put("matchScore", 86)
                .put("reason", "核心职责与背景一致")
                .put("jdEvidence", new JSONArray().put(jdQuote))
                .put("resumeEvidence", new JSONArray().put("拥有产品需求分析与项目落地经历"))
                .put("unknowns", new JSONArray())
                .put("constraintViolations", new JSONArray())
                .toString();
    }

    @Test
    void parseMonthlySalaryLowKCoversCommonChineseFormats() {
        assertEquals(15.0, InternshipPolicy.parseMonthlySalaryLowK("15-25K"), 0.01);
        assertEquals(15.0, InternshipPolicy.parseMonthlySalaryLowK("15k·14薪"), 0.01);
        assertEquals(12.0, InternshipPolicy.parseMonthlySalaryLowK("12千-18千"), 0.01);
        assertEquals(15.0, InternshipPolicy.parseMonthlySalaryLowK("1.5-2.5万/月"), 0.01);
        assertEquals(8.0, InternshipPolicy.parseMonthlySalaryLowK("8000-12000元/月"), 0.01);
        assertEquals(8.0, InternshipPolicy.parseMonthlySalaryLowK("8千-1.2万/月"), 0.01);
        assertEquals(8.0, InternshipPolicy.parseMonthlySalaryLowK("8000-1.2万/月"), 0.01);
        assertEquals(15.0, InternshipPolicy.parseMonthlySalaryLowK("15000-20000/月"), 0.01);
        assertEquals(20.0, InternshipPolicy.parseMonthlySalaryLowK("24万/年"), 0.01);
        assertEquals(15.0, InternshipPolicy.parseMonthlySalaryLowK("18-24万/年"), 0.01);
        assertEquals(20.0 * 10.0 / 12.0, InternshipPolicy.parseMonthlySalaryLowK("20-30万"), 0.05);
        assertEquals(-1.0, InternshipPolicy.parseMonthlySalaryLowK("1万以下"), 0.01);
        assertEquals(-1.0, InternshipPolicy.parseMonthlySalaryLowK("200-300元/天"), 0.01);
        assertEquals(-1.0, InternshipPolicy.parseMonthlySalaryLowK("30元/时"), 0.01);
        assertEquals(-1.0, InternshipPolicy.parseMonthlySalaryLowK("面议"), 0.01);
    }

    @Test
    void englishWordBoundariesAndCampusExperienceBoundsAvoidFalseExclusions() {
        JSONObject intern = baseProfile("intern");
        JSONObject campus = baseProfile("campus_fulltime");
        JSONObject social = baseProfile("social_fulltime");

        // Full-time English titles containing "Internet", "Internal", "International" must NOT be rejected as interns
        JSONObject internetJob = fullTimeJob("Internet Product Manager", "20-30K", "应届生", "Lead internet product roadmap.");
        JSONObject internalJob = fullTimeJob("Internal Audit Specialist", "18-24K", "1-3年", "Conduct internal reviews.");
        JSONObject internationalJob = fullTimeJob("International Marketing", "15-22K", "0-3年", "Expand international growth.");
        assertTrue(InternshipPolicy.preFilterReason(social, internetJob).isBlank());
        assertTrue(InternshipPolicy.preFilterReason(campus, internetJob).isBlank());
        assertTrue(InternshipPolicy.preFilterReason(campus, internalJob).isBlank());
        assertTrue(InternshipPolicy.preFilterReason(campus, internationalJob).isBlank());

        // Campus mode must accept "1-3年", "3年以下" and reject "3-5年", "5年以上"
        assertTrue(InternshipPolicy.preFilterReason(campus, fullTimeJob("产品经理", "15-20K", "3年以下", "负责产品规划。")).isBlank());
        assertFalse(InternshipPolicy.preFilterReason(campus, fullTimeJob("产品经理", "25-35K", "3-5年", "负责产品规划。")).isBlank());

        // Intern mode must NOT treat "Internet" as an internship keyword
        JSONObject fakeIntern = fullTimeJob("Internet Analyst", "200-300元/天", "在校/应届", "Work on internet analytics.");
        assertEquals("review", InternshipPolicy.evaluate(intern, fakeIntern, applyAnswer("Work on internet analytics.")).getString("decision"));

        // Hourly part-time rejected in full-time mode
        assertFalse(InternshipPolicy.preFilterReason(social, fullTimeJob("兼职运营", "35元/时", "不限", "按小时结算")).isBlank());
    }

    @Test
    void proxyParserDailyReportRedactionAndContinuousPolicyWorkCrossPlatform() {
        assertNotNull(PortableModelApi.parseHttpProxy("127.0.0.1:7890"));
        assertNotNull(PortableModelApi.parseHttpProxy("http=127.0.0.1:7890;https=127.0.0.1:7891"));
        assertNull(PortableModelApi.parseHttpProxy("socks5://127.0.0.1:1080"));

        assertTrue(ContinuousDeliveryPolicy.active("2026-04-10"));
        var repo = new ParallelRepository(directory.resolve("daily.db"));
        repo.document("_global", "profile", baseProfile("campus_fulltime"));
        String redacted = DailyReportService.redactPaths("失败于 C:\\Users\\alice\\app 与 /Users/bob/work/app/db 结束");
        assertFalse(redacted.contains("alice"));
        assertFalse(redacted.contains("bob"));
        JSONObject report = DailyReportService.generate(repo, LocalDate.of(2026, 4, 10));
        assertEquals("campus_fulltime", report.getString("jobType"));
        assertTrue(report.getString("markdown").contains("校招全职"));
        assertTrue(report.getString("markdown").contains("全职模式已暂停"));
    }

    @Test
    void preFilterAdaptsAcrossInternCampusAndSocialModes() {
        JSONObject internProfile = baseProfile("intern");
        JSONObject campusProfile = baseProfile("campus_fulltime");
        JSONObject socialProfile = baseProfile("social_fulltime");

        JSONObject internJob = fullTimeJob("AI产品实习生", "200-300元/天", "在校/应届", "负责AI产品需求分析。");
        JSONObject campusJob = fullTimeJob("2026届AI产品经理（校招）", "18-25K·15薪", "应届生", "负责AI产品功能规划与需求分析。");
        JSONObject seniorJob = fullTimeJob("高级AI产品经理", "30-45K·16薪", "3-5年", "要求3年以上互联网产品工作经验。");

        // Intern mode keeps intern job and rejects formal monthly/senior jobs
        assertTrue(InternshipPolicy.preFilterReason(internProfile, internJob).isBlank());
        assertFalse(InternshipPolicy.preFilterReason(internProfile, campusJob).isBlank());
        assertFalse(InternshipPolicy.preFilterReason(internProfile, seniorJob).isBlank());

        // Campus full-time rejects pure intern & 3-5y senior jobs, accepts campus job
        assertFalse(InternshipPolicy.preFilterReason(campusProfile, internJob).isBlank());
        assertTrue(InternshipPolicy.preFilterReason(campusProfile, campusJob).isBlank());
        assertFalse(InternshipPolicy.preFilterReason(campusProfile, seniorJob).isBlank());

        // Social full-time rejects pure intern job, accepts both campus and senior monthly jobs
        assertFalse(InternshipPolicy.preFilterReason(socialProfile, internJob).isBlank());
        assertTrue(InternshipPolicy.preFilterReason(socialProfile, campusJob).isBlank());
        assertTrue(InternshipPolicy.preFilterReason(socialProfile, seniorJob).isBlank());
    }

    @Test
    void fullTimeEvaluateRespectsMonthlyFloorAndNegotiableToggle() {
        String jd = "负责AI产品需求分析与功能落地。";
        JSONObject social = baseProfile("social_fulltime").put("minMonthlySalaryK", 20);

        JSONObject lowSalary = fullTimeJob("AI产品经理", "15-25K", "1-3年", jd);
        JSONObject resLow = InternshipPolicy.evaluate(social, lowSalary, applyAnswer(jd));
        assertEquals("skip", resLow.getString("decision"));
        assertTrue(resLow.getString("reason").contains("20K/月"));

        JSONObject goodSalary = fullTimeJob("AI产品经理", "20-35K·14薪", "1-3年", jd);
        JSONObject resGood = InternshipPolicy.evaluate(social, goodSalary, applyAnswer(jd));
        assertEquals("apply", resGood.getString("decision"));

        JSONObject negotiable = fullTimeJob("AI产品经理", "薪资面议", "1-3年", jd);
        assertEquals("skip", InternshipPolicy.evaluate(social, negotiable, applyAnswer(jd)).getString("decision"));

        JSONObject socialAllowNeg = new JSONObject(social.toString()).put("allowNegotiableSalary", true);
        assertEquals("apply", InternshipPolicy.evaluate(socialAllowNeg, negotiable, applyAnswer(jd)).getString("decision"));
    }

    @Test
    void fingerprintAndPromptSwitchWithJobType() {
        JSONObject intern = baseProfile("intern");
        JSONObject campus = baseProfile("campus_fulltime");
        JSONObject social = baseProfile("social_fulltime");
        JSONObject socialHighFloor = baseProfile("social_fulltime").put("minMonthlySalaryK", 25);

        assertNotEquals(InternshipPolicy.fingerprint(intern), InternshipPolicy.fingerprint(campus));
        assertNotEquals(InternshipPolicy.fingerprint(campus), InternshipPolicy.fingerprint(social));
        assertNotEquals(InternshipPolicy.fingerprint(social), InternshipPolicy.fingerprint(socialHighFloor));

        JSONObject job = fullTimeJob("AI产品经理", "20-30K", "1-3年", "负责AI产品需求分析。");
        assertTrue(InternshipPolicy.prompt(intern, job).contains("你是实习岗位审阅员"));
        assertTrue(InternshipPolicy.prompt(campus, job).contains("你是校招全职岗位审阅员"));
        assertTrue(InternshipPolicy.prompt(social, job).contains("你是社招全职岗位审阅员"));
    }

    @Test
    void zhilianRecommendSwitchesUrlBetweenCampusAndSocial() {
        var store = new InternshipStore(directory.resolve("zhilian"));
        var site = new InternshipNativeSites(store, "zhilian", JSONObject::new);
        assertEquals(List.of(InternshipNativeSites.ZHILIAN_CAMPUS_RECOMMEND),
                site.listingUrls(baseProfile("intern").put("source", "recommend")));
        assertEquals(List.of(InternshipNativeSites.ZHILIAN_CAMPUS_RECOMMEND),
                site.listingUrls(baseProfile("campus_fulltime").put("source", "recommend")));
        assertEquals(List.of("https://www.zhaopin.com/"),
                site.listingUrls(baseProfile("social_fulltime").put("source", "recommend")));
    }

    @Test
    void internshipStoreKeepsFullTimeCandidatesInFullTimeMode() {
        var store = new InternshipStore(directory.resolve("store"));
        JSONObject social = baseProfile("social_fulltime");
        store.saveSettings(social);
        String round = store.beginRound(5);
        JSONObject job = fullTimeJob("AI产品经理", "20-30K", "1-3年", "负责AI产品需求分析。");
        store.save("ft1", new JSONObject()
                .put("job", job)
                .put("status", "screened")
                .put("roundId", round)
                .put("settingsHash", InternshipPolicy.fingerprint(social))
                .put("result", new JSONObject(applyAnswer("负责AI产品需求分析。"))));
        assertEquals(1, store.candidateRecords().length());
        assertEquals(0, store.archiveFormalRecords());
        assertDoesNotThrow(() -> store.approve("ft1"));
    }

    @Test
    void companyDailyCapCountsTodayAttemptedDeliveriesOnly() {
        LocalDate today = LocalDate.of(2026, 12, 10);
        Instant todayInstant = today.atTime(10, 0).atZone(InternshipSchedule.ZONE).toInstant();
        Instant yesterdayInstant = today.minusDays(1).atTime(10, 0).atZone(InternshipSchedule.ZONE).toInstant();
        JSONObject records = new JSONObject()
                .put("a", new JSONObject().put("status", "complete").put("updatedAt", todayInstant.toString()).put("job", new JSONObject().put("company", "字节跳动")))
                .put("b", new JSONObject().put("status", "complete").put("alreadySubmittedOnPlatform", true).put("updatedAt", todayInstant.toString()).put("job", new JSONObject().put("company", "字节跳动")))
                .put("c", new JSONObject().put("status", "screened").put("updatedAt", todayInstant.toString()).put("job", new JSONObject().put("company", "字节跳动")))
                .put("d", new JSONObject().put("status", "complete").put("updatedAt", yesterdayInstant.toString()).put("job", new JSONObject().put("company", "字节跳动")))
                .put("e", new JSONObject().put("status", "complete").put("updatedAt", todayInstant.toString()).put("job", new JSONObject().put("company", "其他公司")));
        assertEquals(1, InternshipRunner.companyDeliveriesToday(records, "字节跳动", today));
    }

    @Test
    void shixisengAutoBlockedInFullTimeModeAndProtectedFromRetry() {
        var repo = new ParallelRepository(directory.resolve("wb.db"));
        JSONObject profile = baseProfile("social_fulltime");
        var base = mock(InternshipRunner.class);
        var browser = mock(com.getjobs.worker.manager.PlaywrightManager.class);
        var model = mock(InternshipModel.class);
        when(browser.isolated(anyString(), any(), anyBoolean(), anyBoolean())).thenReturn(mock(com.getjobs.worker.manager.PlaywrightManager.class));
        when(base.isolated(any(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(mock(InternshipRunner.class));
        var worker = new PlatformWorker("shixiseng", repo, () -> profile, base, browser, model, false, false, false, false);
        String blocked = worker.blocked("2026-12-10");
        assertTrue(blocked.contains("实习僧仅支持实习岗位"));
        assertTrue(RoundDispatcher.protectedPause(blocked));

        profile.put("jobType", "intern");
        assertEquals("", worker.blocked("2026-12-10"));
    }

    @Test
    void workbenchPreservesPerModePresetsAndUnconfirmsFirstSwitch() {
        var repo = new ParallelRepository(directory.resolve("presets.db"));
        repo.document("_global", "profile", baseProfile("intern").put("greeting", "您好，每周可实习5天"));
        var base = mock(InternshipRunner.class);
        var browser = mock(com.getjobs.worker.manager.PlaywrightManager.class);
        var model = mock(InternshipModel.class);
        when(model.status()).thenReturn(Map.of("model", "demo"));
        when(browser.isolated(anyString(), any(), anyBoolean(), anyBoolean())).thenReturn(mock(com.getjobs.worker.manager.PlaywrightManager.class));
        when(base.isolated(any(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any())).thenAnswer(call -> {
            var fork = mock(InternshipRunner.class);
            when(fork.status()).thenReturn(Map.of("progress", "就绪"));
            return fork;
        });
        var wb = new ParallelWorkbench(repo, base, browser, model);
        org.springframework.test.util.ReflectionTestUtils.setField(wb, "enabled", true);
        wb.initialize();
        wb.saveConfig("boss", new JSONObject().put("keywords", new JSONArray().put("AI产品实习")));

        // First switch to social_fulltime: unconfirms automatically to avoid accidental send with intern greeting
        wb.saveProfile(new JSONObject().put("jobType", "social_fulltime"));
        assertEquals("social_fulltime", wb.profile().getString("jobType"));
        assertFalse(wb.profile().getBoolean("confirmed"));

        // Save social_fulltime settings & keywords
        wb.saveProfile(new JSONObject().put("jobType", "social_fulltime").put("greeting", "您好，应聘正式AI产品经理").put("minMonthlySalaryK", 25).put("confirmed", true));
        wb.saveConfig("boss", new JSONObject().put("keywords", new JSONArray().put("高级AI产品经理")));

        // Switch back to intern: original intern greeting, confirmed=true, and BOSS keywords restored!
        wb.saveProfile(new JSONObject().put("jobType", "intern"));
        assertEquals("您好，每周可实习5天", wb.profile().getString("greeting"));
        assertTrue(wb.profile().getBoolean("confirmed"));
        assertEquals("AI产品实习", wb.worker("boss").config().getJSONArray("keywords").getString(0));

        // Switch back to social_fulltime: social preset restored!
        wb.saveProfile(new JSONObject().put("jobType", "social_fulltime"));
        assertEquals("您好，应聘正式AI产品经理", wb.profile().getString("greeting"));
        assertEquals(25, wb.profile().getInt("minMonthlySalaryK"));
        assertEquals("高级AI产品经理", wb.worker("boss").config().getJSONArray("keywords").getString(0));
    }
}
