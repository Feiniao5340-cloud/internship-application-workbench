package com.getjobs.worker.boss;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;
class InternshipModelReconnectTest {
 @Test void transientNetworkErrorsRetrySameJudgmentUntilRecovered(){
  var calls=new AtomicInteger();var m=new InternshipModel(null){
   @Override protected String request(String p,BooleanSupplier s){if(calls.incrementAndGet()<3)throw new IllegalStateException("TLS handshake eof");return "{\"decision\":\"apply\"}";}
   @Override protected void reconnectWait(BooleanSupplier s,int f){}
  };
  assertTrue(m.classify("test",()->false).contains("apply"));assertEquals(3,calls.get());
 }
 @Test void quotaAndInvalidResultsAreNotNetworkRetryLoops(){
  assertFalse(InternshipModel.transientNetworkFailure(new IllegalStateException("HTTP 429 usage limit")));
  assertFalse(InternshipModel.transientNetworkFailure(new org.json.JSONException("invalid json")));
 }
}
