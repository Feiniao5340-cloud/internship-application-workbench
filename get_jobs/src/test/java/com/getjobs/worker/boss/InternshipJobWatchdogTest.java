package com.getjobs.worker.boss;

import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import com.getjobs.worker.manager.PlaywrightManager;
import static org.junit.jupiter.api.Assertions.*;

class InternshipJobWatchdogTest {
    @Test void blockedBrowserExpiresOnceAndResumesWithoutForgettingFailureStreak() {
        AtomicLong time=new AtomicLong();AtomicInteger aborts=new AtomicInteger();
        try(var guard=new InternshipJobWatchdog(time::get,()->false,aborts::incrementAndGet,false)) {
            guard.begin("https://example.test/job1");time.set(TimeUnit.SECONDS.toNanos(59));guard.tick();assertEquals(0,aborts.get());
            time.set(TimeUnit.SECONDS.toNanos(60));guard.tick();guard.tick();assertTrue(guard.expired());assertEquals(1,aborts.get());
            assertThrows(InternshipJobWatchdog.Expired.class,guard::success);
            assertEquals(1,guard.recovered());
            for(int n=2;n<=6;n++)assertEquals(n,guard.abnormal());
            guard.begin("https://example.test/good");guard.success();assertEquals(1,guard.abnormal());
        }
    }
    @Test void modelReconnectAndInFlightSendAreNeverAbortedByBrowserWatchdog() {
        AtomicLong time=new AtomicLong();AtomicInteger aborts=new AtomicInteger();AtomicBoolean sending=new AtomicBoolean();
        try(var guard=new InternshipJobWatchdog(time::get,sending::get,aborts::incrementAndGet,false)) {
            guard.begin("job");guard.suspend(true);time.set(TimeUnit.HOURS.toNanos(1));guard.tick();assertFalse(guard.expired());
            guard.suspend(false);sending.set(true);time.addAndGet(TimeUnit.MINUTES.toNanos(2));guard.tick();assertEquals(0,aborts.get());
            sending.set(false);time.addAndGet(TimeUnit.SECONDS.toNanos(59));guard.tick();assertEquals(0,aborts.get());
            time.addAndGet(TimeUnit.SECONDS.toNanos(1));guard.tick();assertEquals(1,aborts.get());
        }
    }
    @Test void onlyExactMainBrowserProfileCanBeTerminated() {
        Path profile=Path.of("data/parallel/browsers/boss");String arg="--user-data-dir="+profile.toAbsolutePath();
        assertTrue(PlaywrightManager.ownsBrowserArguments(new String[]{arg,"--remote-debugging-pipe"},profile));
        assertFalse(PlaywrightManager.ownsBrowserArguments(new String[]{arg+"-other"},profile));
        assertFalse(PlaywrightManager.ownsBrowserArguments(new String[]{arg,"--type=renderer"},profile));
        assertFalse(PlaywrightManager.ownsBrowserArguments(new String[]{"--user-data-dir=personal"},profile));
        assertFalse(PlaywrightManager.ownsBrowserArguments(new String[]{},profile));
    }
    @Test void technicalModelErrorsNeverAskForWebsiteVerification() {
        assertFalse(InternshipJobWatchdog.attentionRequired("模型网络波动，正在自动重连"));
        assertFalse(InternshipJobWatchdog.attentionRequired("模型返回JSON不符合约定"));
        assertTrue(InternshipJobWatchdog.attentionRequired("请手动登录账号"));
        assertTrue(InternshipJobWatchdog.attentionRequired("安全验证未完成"));
    }
    @Test void failedOwnershipCheckCannotBeReportedAsSuccessfulBrowserRecovery() {
        AtomicLong time=new AtomicLong();
        try(var guard=new InternshipJobWatchdog(time::get,()->false,()->{throw new IllegalStateException("identity unavailable");},false)) {
            guard.begin("job");time.set(TimeUnit.SECONDS.toNanos(60));guard.tick();
            assertThrows(IllegalStateException.class,guard::awaitAbort);
        }
    }
}
