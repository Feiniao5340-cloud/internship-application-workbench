package com.getjobs.worker.boss;

import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Owns no browser objects: the timer can only abort a verified, isolated browser process. */
public final class InternshipJobWatchdog implements AutoCloseable {
    private final LongSupplier now;
    private final BooleanSupplier protectedOperation;
    private final Runnable abort;
    private final ScheduledExecutorService timer;
    private long since;
    private String target="";
    private boolean expired, suspended, aborting;
    private RuntimeException abortFailure;
    private int consecutive;
    public InternshipJobWatchdog(BooleanSupplier protectedOperation,Runnable abort) {
        this(System::nanoTime,protectedOperation,abort,true);
    }
    InternshipJobWatchdog(LongSupplier now,BooleanSupplier protectedOperation,Runnable abort,boolean schedule) {
        this.now=now;this.protectedOperation=protectedOperation;this.abort=abort;
        timer=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"internship-job-watchdog");t.setDaemon(true);return t;});
        if(schedule)timer.scheduleWithFixedDelay(this::tick,1,1,TimeUnit.SECONDS);
    }
    public synchronized void begin(String url) {
        if(expired)throw new Expired();
        target=url;since=now.getAsLong();suspended=false;
    }
    /** Model calls have their own bounded attempt and indefinite network reconnection policy. */
    public synchronized void suspend(boolean value) {suspended=value;since=now.getAsLong();}
    public synchronized void success() {if(expired)throw new Expired();consecutive=0;target="";}
    public synchronized void idle() {target="";}
    public synchronized boolean expired(){return expired;}
    public synchronized String target(){return target;}
    public synchronized int recovered(){expired=false;target="";suspended=false;return ++consecutive;}
    public synchronized int abnormal(){return ++consecutive;}
    public synchronized void awaitAbort() {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(aborting&&System.nanoTime()<until)try{wait(250);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("浏览器恢复已取消",e);}
        if(aborting||abortFailure!=null)throw new IllegalStateException("未能安全恢复本平台浏览器，保留暂停等待处理",abortFailure);
    }
    public static boolean attentionRequired(String reason) {
        return String.valueOf(reason).matches("(?s).*(未登录|登录失效|登录或验证|登录身份|手动登录|安全验证|验证码|滑动验证|访问受限|访问被拒绝|选择站内简历|完善资料).*" );
    }
    void tick() {
        synchronized(this) {
            if(target.isBlank()||expired)return;
            if(suspended||protectedOperation.getAsBoolean()){since=now.getAsLong();return;}
            if(now.getAsLong()-since<TimeUnit.SECONDS.toNanos(60))return;
            expired=true;aborting=true;abortFailure=null;
        }
        try{abort.run();}catch(RuntimeException failure){synchronized(this){abortFailure=failure;}}
        finally{synchronized(this){aborting=false;notifyAll();}}
    }
    public static final class Expired extends IllegalStateException {public Expired(){super("当前岗位读取超过一分钟，已跳过并保留发送锁");}}
    public static final class DiagnosisRequired extends IllegalStateException {public DiagnosisRequired(){super("连续第六个异常岗位，触发诊断恢复");}}
    @Override public void close(){timer.shutdownNow();}
}
