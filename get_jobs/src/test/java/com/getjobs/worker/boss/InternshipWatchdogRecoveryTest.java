package com.getjobs.worker.boss;

import com.getjobs.worker.manager.PlaywrightManager;
import org.json.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InternshipWatchdogRecoveryTest {
    @TempDir Path directory;
    @Test void sendTimeoutCancelsOnlyThatAttemptWithoutStoppingTheFollowingJobs() {
        var runner=new InternshipRunner(new InternshipStore(directory),null,null,null,null,null);
        ReflectionTestUtils.setField(runner,"deliveryInFlight",true);
        ReflectionTestUtils.setField(runner,"deliveryStartedNanos",System.nanoTime()-java.util.concurrent.TimeUnit.SECONDS.toNanos(61));
        assertTrue(runner.shouldStop());
        ReflectionTestUtils.setField(runner,"deliveryInFlight",false);
        assertFalse(runner.shouldStop());
    }
    @Test void browserRecoveryPreservesRoundUnknownSendAndRemainingReadBudget() throws Exception {
        var store=new InternshipStore(directory);var manager=mock(PlaywrightManager.class);
        var runner=spy(new InternshipRunner(store,null,manager,null,null,null));
        when(manager.callOnPlaywright(any())).thenAnswer(call->((Callable<?>)call.getArgument(0)).call());
        var calls=new AtomicInteger();String[] round={""};
        doAnswer(call->{
            JSONObject settings=call.getArgument(0);
            if(calls.incrementAndGet()==1) {
                round[0]=store.beginRound(3);settings.put("_guardRound",round[0]);
                store.save("unknown",new JSONObject().put("roundId",round[0]).put("status","native_attempted")
                        .put("job",new JSONObject().put("url","https://test/unknown").put("title","产品实习生").put("salary","200/天").put("jd","产品需求"))
                        .put("result",new JSONObject().put("decision","review")));
                var guard=(InternshipJobWatchdog)ReflectionTestUtils.getField(runner,"jobWatchdog");guard.begin("https://test/stuck");
                ReflectionTestUtils.setField(guard,"since",System.nanoTime()-java.util.concurrent.TimeUnit.SECONDS.toNanos(61));guard.tick();
                throw new InternshipJobWatchdog.Expired();
            }
            assertEquals(round[0],settings.getString("_guardRound"));assertEquals(2,settings.getInt("maxScan"));assertEquals(30,settings.getInt("maxSend"));
            assertTrue(InternshipRunner.resumedUrls(settings).contains("https://test/stuck"));
            assertTrue(InternshipRunner.resumedUrls(settings).contains("https://test/unknown"));
            assertEquals("native_attempted",store.get("unknown").getString("status"));
            return null;
        }).when(runner).scan(any());
        var settings=new JSONObject().put("platform","boss").put("maxScan",3).put("maxSend",30);
        ReflectionTestUtils.invokeMethod(runner,"runGuardedCollection",settings);
        assertEquals(2,calls.get());assertEquals(3,settings.getInt("maxScan"));
        verify(manager,times(1)).abortOwnedBrowserForStall();verify(manager,times(1)).ensureReady();
        assertEquals(round[0],store.roundSummary().getString("id"));
    }
}
