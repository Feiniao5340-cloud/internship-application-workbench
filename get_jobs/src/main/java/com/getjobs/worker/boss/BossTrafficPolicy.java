package com.getjobs.worker.boss;

import java.time.*;
import org.json.*;

/** Conservative local limits, not a claim about the website's permitted rate. */
public final class BossTrafficPolicy {
    private BossTrafficPolicy() {}
    public static Instant next(JSONObject state,String kind,Instant now) {
        long seconds=switch(kind){case "list"->60;case "detail"->10;case "send"->90;default->throw new IllegalArgumentException("Unknown traffic kind");};
        Instant due=state.has(kind)?Instant.parse(state.getString(kind)).plusSeconds(seconds):now;
        if(kind.equals("send")) {
            var recent=new java.util.ArrayList<Instant>();
            for(Object value:state.optJSONArray("sendStarts")==null?new JSONArray():state.getJSONArray("sendStarts")) {
                Instant at=Instant.parse(value.toString());if(at.isAfter(now.minusSeconds(3600)))recent.add(at);
            }
            recent.sort(java.util.Comparator.naturalOrder());
            if(recent.size()>=40){Instant cap=recent.get(recent.size()-40).plusSeconds(3600);if(cap.isAfter(due))due=cap;}
        }
        return due.isAfter(now)?due:now;
    }
    public static JSONObject record(JSONObject state,String kind,Instant now) {
        state.put(kind,now.toString());
        if(kind.equals("send")) {
            JSONArray recent=new JSONArray();for(Object value:state.optJSONArray("sendStarts")==null?new JSONArray():state.getJSONArray("sendStarts"))
                if(Instant.parse(value.toString()).isAfter(now.minusSeconds(3600)))recent.put(value);
            state.put("sendStarts",recent.put(now.toString()));
        }
        return state;
    }
    public static boolean restricted(String url,String message){return url.contains("/403.html")||String.valueOf(message).matches("(?s).*(访问受限|账号异常|账户异常|操作频繁|暂时被限制访问).*" );}
}
