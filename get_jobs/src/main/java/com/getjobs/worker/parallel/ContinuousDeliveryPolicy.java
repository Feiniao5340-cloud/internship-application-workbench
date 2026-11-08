package com.getjobs.worker.parallel;

import org.json.JSONObject;
import java.time.LocalDate;

/** Daily total is observed, never reserved or divided between platforms. */
public final class ContinuousDeliveryPolicy {
    public static final LocalDate EFFECTIVE_FROM=LocalDate.of(2026,11,1);
    public static final int TARGET=200;
    private ContinuousDeliveryPolicy() {}
    public static boolean active(String day){return !LocalDate.parse(day).isBefore(EFFECTIVE_FROM);}
    public static boolean exceeded(ParallelRepository repository,String day){return active(day)&&repository.confirmedDeliveries(day)>TARGET;}
    public static JSONObject status(ParallelRepository repository,String day){
        int total=repository.confirmedDeliveries(day);
        return new JSONObject().put("effectiveFrom",EFFECTIVE_FROM.toString()).put("active",active(day))
                .put("target",TARGET).put("confirmed",total).put("exceeded",active(day)&&total>TARGET);
    }
}
