package com.getjobs.worker.parallel;

import com.getjobs.worker.boss.*;
import com.getjobs.worker.manager.PlaywrightManager;
import jakarta.annotation.*;
import org.json.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import java.nio.file.*;
import java.time.*;
import java.util.*;

@Service
public class ParallelWorkbench {
    private final ParallelRepository repository;
    private final InternshipRunner base;
    private final PlaywrightManager browser;
    private final InternshipModel model;
    private final Map<String,PlatformWorker> workers=new LinkedHashMap<>();
    private ParallelModelPool modelPool;
    private RoundDispatcher dispatcher;
    @Value("${internship.v2.enabled:false}") private boolean enabled;
    @Value("${internship.v2.live-enabled:false}") private boolean live;
    @Value("${internship.v2.sending-enabled:false}") private boolean sending;
    @Value("${internship.v2.model-enabled:false}") private boolean modeling;
    @Value("${internship.v2.protect-production-accounts:true}") private boolean protect;
    @Value("${internship.v2.notifications-enabled:false}") private boolean notifications;
    @Value("${internship.v2.dev-deadline:}") private String deadline="";
    @Value("${server.port:9537}") private int serverPort=9537;
    private volatile boolean deadlineStopped;
    public Clock clock=Clock.systemUTC();
    public ParallelWorkbench(ParallelRepository repository,InternshipRunner base,PlaywrightManager browser,InternshipModel model){this.repository=repository;this.base=base;this.browser=browser;this.model=model;}
    @PostConstruct public void initialize() {
        if(!enabled)return;
        var notifier=InternshipFailureNotifier.isolated(Path.of("data","parallel","notifications"),Path.of("..","显示投递异常通知.ps1"),notifications);
        repository.onEvent(notifier::report);
        if(repository.document("_global","profile").isEmpty())repository.document("_global","profile",InternshipPolicy.defaults());
        JSONObject profile=profile();modelPool=new ParallelModelPool(model,3);
        for(String id:Platforms.IDS) {
            if(repository.document(id,"config").isEmpty())repository.document(id,"config",new JSONObject().put("enabled",false).put("sendEnabled",false).put("resumeReady",false)
                    .put("maxScan",profile.getInt("maxScan")).put("maxSend",profile.getInt("maxSend")).put("intervalSeconds",profile.getInt("intervalSeconds")).put("refreshRounds",profile.getInt("refreshRounds")).put("keywords",profile.getJSONArray("keywords")));
            if(!Platforms.available(id)){JSONObject retired=repository.document(id,"config");retired.put("enabled",false).put("sendEnabled",false);repository.document(id,"config",retired);}
            workers.put(id,new PlatformWorker(id,repository,this::profile,base,browser,modelPool,live,sending,modeling,protect));
            if(id.equals("job51")&&!repository.document(id,"config").optString("siteAdapter").equals(InternshipYingjiesheng.ADAPTER)) {
                JSONObject c=repository.document(id,"config");c.put("siteAdapter",InternshipYingjiesheng.ADAPTER).put("resumeReady",false).put("sendEnabled",false).put("enabled",false);repository.document(id,"config",c);
                workers.get(id).store.updateSchedule(s->{JSONObject state=s.getJSONObject("platforms").getJSONObject(id);s.put("retired51jobState",new JSONObject(state.toString()));state.remove("holdDate");state.remove("holdReason");});
            }
        }
        Map<String,RoundDispatcher.Worker> dispatchWorkers=new LinkedHashMap<>();dispatchWorkers.putAll(workers);
        dispatcher=new RoundDispatcher(repository,dispatchWorkers,p->Platforms.available(p)&&repository.document(p,"config").optBoolean("enabled"));
    }
    public void requireWindow() {
        if(!enabled)throw new IllegalStateException("并行开发服务未启用");
        if(windowExpired())throw new IllegalStateException("本次开发窗口已结束，等待用户安排下一窗口；生产1.7.1继续运行");
    }
    private boolean windowExpired(){return !deadline.isBlank()&&!clock.instant().isBefore(OffsetDateTime.parse(deadline).toInstant());}
    public PlatformWorker worker(String id){Platforms.require(id);return workers.get(id);}
    public JSONObject profile(){
        JSONObject merged=InternshipPolicy.defaults(),saved=repository.document("_global","profile");
        for(String key:saved.keySet())merged.put(key,saved.get(key));
        return merged;
    }
    private static final List<String> PRESET_FIELDS = List.of(
            "targetDirections","excludedDirections","constraintsText","greeting","cities","companyBlacklist",
            "minDailySalary","minMonthlySalaryK","allowNegotiableSalary","maxCompanyApplicationsPerDay","confirmed"
    );
    public synchronized void saveProfile(JSONObject update) {
        requireWindow();JSONObject c=profile();
        String oldType=InternshipPolicy.jobType(c);
        boolean modeSwitch=update.has("jobType")&&!InternshipPolicy.jobType(update).equals(oldType);
        JSONObject presets=repository.document("_global","profile_presets");
        if(modeSwitch) {
            String newType=InternshipPolicy.jobType(update);
            // Save outgoing mode snapshot (including per-platform keywords)
            presets.put(oldType,captureModePreset(c));
            if(presets.has(newType)) {
                JSONObject restored=presets.getJSONObject(newType);
                for(String k:PRESET_FIELDS)if(restored.has(k))c.put(k,restored.get(k));
                JSONObject pkw=restored.optJSONObject("platformKeywords");
                if(pkw!=null) {
                    for(String pid:Platforms.IDS) {
                        if(pkw.has(pid)&&workers.containsKey(pid)) {
                            JSONObject cfg=workers.get(pid).config();
                            cfg.put("keywords",pkw.getJSONArray(pid));
                            repository.document(pid,"config",cfg);
                        }
                    }
                }
            } else {
                // First time entering this jobType: require explicit user review before automatic sending.
                c.put("confirmed",false);
            }
        }
        for(String key:update.keySet()){if(!c.has(key))throw new IllegalArgumentException("未知资料字段："+key);c.put(key,update.get(key));}
        InternshipPolicy.validateSettings(c);
        repository.document("_global","profile",c);
        presets.put(InternshipPolicy.jobType(c),captureModePreset(c));
        repository.document("_global","profile_presets",presets);
        syncIdleWorkerSettings();
    }
    private JSONObject captureModePreset(JSONObject profile) {
        JSONObject snap=new JSONObject();
        for(String k:PRESET_FIELDS)if(profile.has(k))snap.put(k,profile.get(k));
        JSONObject pkw=new JSONObject();
        for(String pid:Platforms.IDS) {
            if(workers.containsKey(pid))pkw.put(pid,workers.get(pid).config().optJSONArray("keywords",new JSONArray()));
        }
        snap.put("platformKeywords",pkw);
        return snap;
    }
    private void syncIdleWorkerSettings() {
        for(PlatformWorker w:workers.values()) {
            if(!w.running()) {
                try { w.store.saveSettings(w.effective()); } catch(RuntimeException ignored) {}
            }
        }
    }
    public synchronized void saveConfig(String id,JSONObject update) {
        requireWindow();PlatformWorker worker=worker(id);JSONObject config=worker.config();Set<String> allowed=Set.of("enabled","sendEnabled","resumeReady","maxScan","maxSend","intervalSeconds","refreshRounds","keywords","browserMode");
        if(update.has("browserMode")&&(!Set.of("headless","background").contains(update.getString("browserMode"))||(!Platforms.available(id)&&update.getString("browserMode").equals("background"))))throw new IllegalArgumentException("仅已接入的平台可使用普通Chrome后台运行");
        for(String key:update.keySet())if(!allowed.contains(key))throw new IllegalArgumentException("不能修改该平台字段："+key);
        if(!Platforms.available(id)&&(update.optBoolean("enabled")||update.optBoolean("sendEnabled")))throw new IllegalStateException("该平台已按用户要求停止接入");
        for(String key:update.keySet())config.put(key,update.get(key));
        for(String field:List.of("enabled","sendEnabled","resumeReady"))config.getBoolean(field);
        JSONObject validate=profile().put("platform",id);for(String field:List.of("maxScan","maxSend","intervalSeconds","refreshRounds","keywords"))validate.put(field,config.get(field));InternshipPolicy.validateSettings(validate);
        repository.document(id,"config",config);
        if(update.has("keywords")) {
            JSONObject cur=profile(),presets=repository.document("_global","profile_presets");
            presets.put(InternshipPolicy.jobType(cur),captureModePreset(cur));
            repository.document("_global","profile_presets",presets);
        }
    }
    public Map<String,Object> status() {
        String jobType=InternshipPolicy.jobType(profile());
        Map<String,Object> result=new LinkedHashMap<>();result.put("name","求职投递工作台");result.put("version","2.3.0");result.put("distribution","portable-preview");
        result.put("jobType",jobType);result.put("jobTypeLabel",InternshipPolicy.jobTypeLabel(jobType));
        result.put("development",true);result.put("liveEnabled",live);result.put("sendingEnabled",sending);result.put("modelEnabled",modeling);result.put("protectProductionAccounts",protect);
        result.put("notificationsEnabled",notifications);
        result.put("deadline",deadline);result.put("deadlineStopped",deadlineStopped||windowExpired());
        result.put("dailyDeliveryTarget",ContinuousDeliveryPolicy.status(repository,LocalDate.now(clock.withZone(RoundDispatcher.ZONE)).toString()).toMap());
        result.put("scheduleConfig",scheduleConfig().toMap());
        result.put("maxConcurrentPlatforms",3);result.put("model",modelPool==null?Map.of():modelPool.status());result.put("schedule",dispatcher==null?Map.of():dispatcher.state().toMap());
        result.put("hasLegacyJob51History",hasLegacyJob51History());
        result.put("platforms",workers.values().stream().filter(w->Platforms.available(w.id)).map(PlatformWorker::status).toList());return result;
    }
    public boolean anyPlatformRunning() { return workers.values().stream().anyMatch(PlatformWorker::running); }
    public boolean hasLegacyJob51History() { return !repository.rounds("job51").isEmpty(); }
    public JSONObject dailyReport(String dateText, boolean persist) throws java.io.IOException {
        LocalDate day = (dateText == null || dateText.isBlank()) ? LocalDate.now(clock.withZone(RoundDispatcher.ZONE)) : LocalDate.parse(dateText.trim());
        return persist ? DailyReportService.save(repository, day) : DailyReportService.generate(repository, day);
    }
    public JSONObject scheduleConfig(){return ScheduleRule.load(repository);}
    public synchronized JSONObject saveScheduleConfig(JSONObject update) {
        requireWindow();
        JSONObject normalized = ScheduleRule.normalizeAndValidate(update);
        repository.document("_global", "schedule_config", normalized);
        return normalized;
    }
    public Map<String,Object> modelConfig(){return modelPool==null?model.publicConfig():modelPool.publicConfig();}
    public synchronized Map<String,Object> saveModelConfig(JSONObject update) {
        requireWindow();
        for (PlatformWorker w : workers.values()) {
            if (w.running()) throw new IllegalStateException("请先等待当前运行中的平台轮次结束后再切换模型配置");
        }
        System.setProperty("server.port", String.valueOf(serverPort));
        Map<String,Object> cfg = (modelPool==null?model:modelPool).updateRuntimeConfig(update, ModelRuntimeConfig.launcherConfigPath(), true);
        modeling = true;
        for (PlatformWorker w : workers.values()) {
            w.runner.capabilities(live, sending, true);
        }
        return cfg;
    }
    public Map<String,Object> discoverModels(JSONObject request){return (modelPool==null?model:modelPool).discoverModels(request);}
    public synchronized void enableSchedule(boolean value){requireWindow();dispatcher.setEnabled(value);}
    public synchronized void start(String id,String source){requireWindow();if(!Platforms.available(id))throw new IllegalStateException("该平台已按用户要求停止接入");PlatformWorker w=worker(id);if(w.protectedAccount())throw new IllegalStateException("生产账号保护，开发版不运行旧版账号");String blocked=w.blocked(LocalDate.now(clock.withZone(RoundDispatcher.ZONE)).toString());if(!blocked.isBlank())throw new IllegalStateException(blocked);dispatcher.enqueueManual(id,source);dispatcher.tick();}
    public synchronized void benchmark(String id,String source){requireWindow();if(!Set.of("boss","shixiseng").contains(id)||!Set.of("recommend","search").contains(source))throw new IllegalArgumentException("仅允许BOSS和实习僧测试");PlatformWorker w=worker(id);dispatcher.control(id,()->w.startBenchmark(source));}
    public synchronized void pause(String id){JSONObject config=worker(id).config();config.put("holdDate",LocalDate.now(clock.withZone(RoundDispatcher.ZONE)).toString()).put("holdReason","用户手动暂停该平台");repository.document(id,"config",config);dispatcher.pausePlatform(id);}
    public synchronized void resume(String id){requireWindow();if(!Platforms.available(id))throw new IllegalStateException("该平台已停用，仅保留历史记录");PlatformWorker w=worker(id);if(w.running())throw new IllegalStateException("该平台仍在运行");String day=LocalDate.now(clock.withZone(RoundDispatcher.ZONE)).toString();JSONObject p=w.store.scheduleState().getJSONObject("platforms").getJSONObject(id);if(day.equals(p.optString("quotaDate")))throw new IllegalStateException("当日上限仍有效，不能恢复发送");JSONObject c=w.config();c.remove("holdDate");c.remove("holdReason");repository.document(id,"config",c);w.store.updateSchedule(s->{JSONObject target=s.getJSONObject("platforms").getJSONObject(id);target.remove("holdDate");target.remove("holdReason");});dispatcher.cancelRecovery(id);repository.event(id,day,"user_resume","用户恢复该平台；部分发送及当天去重记录未清除");}
    public synchronized void pauseAll(){if(dispatcher!=null){dispatcher.setEnabled(false);workers.values().forEach(PlatformWorker::stopGraceful);}}
    public Object checkSession(String id){requireWindow();if(!Platforms.available(id))throw new IllegalStateException("该平台已按用户要求停止接入");PlatformWorker w=worker(id);dispatcher.control(id,w::reserveControl);return w.checkReservedSession();}
    public Object browserDisplay(String id,boolean visible){requireWindow();if(!Platforms.available(id))throw new IllegalStateException("该平台已停止接入");PlatformWorker w=worker(id);dispatcher.control(id,w::reserveControl);return w.checkReservedSession(visible);}
    public Object diagnostic(String id,String url){requireWindow();PlatformWorker w=worker(id);dispatcher.control(id,w::reserveControl);return w.reservedDiagnostic(url);}
    public Object verifyReceipt(String id,String job,String url){requireWindow();if(!Set.of("zhilian","job51").contains(id))throw new IllegalArgumentException("该平台未提供站内回执核对");PlatformWorker w=worker(id);dispatcher.control(id,w::reserveControl);return w.verifyReservedReceipt(job,url);}
    public void continueNative(String id,String job){requireWindow();if(!Platforms.available(id))throw new IllegalStateException("该平台已停用，仅保留历史记录");PlatformWorker w=worker(id);dispatcher.control(id,()->w.continueNative(job));}
    public JSONObject records(String id,String round) {
        PlatformWorker w=worker(id);String selected=round==null||round.isBlank()?w.store.roundSummary().optString("id"):round;
        JSONObject records=selected.isBlank()?new JSONObject():repository.candidates(id,selected);
        String current=InternshipPolicy.fingerprint(w.effective());for(String key:records.keySet()){JSONObject e=records.getJSONObject(key);e.put("assessmentCurrent",current.equals(e.optString("settingsHash")));e.put("manualConfirmed",InternshipPolicy.manuallyConfirmed(w.effective(),e));}
        return records;
    }
    public JSONArray rounds(String id){if(id!=null)Platforms.require(id);return repository.rounds(id);}
    public JSONArray events(){return repository.events();}
    public Object checkModel(){requireWindow();if(!modeling)throw new IllegalStateException("当前工作台未开启模型");var result=modelPool.check(this::windowExpired);
        var positive=(Map<?,?>)result.get("sample");var negative=(Map<?,?>)result.get("negativeSample");
        if(!positive.get("decision").equals("apply")||!negative.get("decision").equals("skip"))throw new IllegalStateException("岗位理解自检未通过：正向样例="+positive.get("decision")+"（"+positive.get("reason")+"）；负向样例="+negative.get("decision")+"（"+negative.get("reason")+"）");return result;}
    public void reassess(String id,String job){requireWindow();PlatformWorker w=worker(id);dispatcher.control(id,()->{w.store.saveSettings(w.effective());w.runner.reassess(job);});}
    public void deliver(String id,String job,boolean acceptance){requireWindow();if(!Platforms.available(id))throw new IllegalStateException("该平台已按用户要求停止接入");PlatformWorker w=worker(id);dispatcher.control(id,()->{String blocked=w.blocked(LocalDate.now(clock.withZone(RoundDispatcher.ZONE)).toString());if(!blocked.isBlank())throw new IllegalStateException(blocked);w.manualSend(job,acceptance);});}
    public void reconcile(String id,String job,JSONObject request){requireWindow();PlatformWorker w=worker(id);dispatcher.control(id,()->{String outcome=request.getString("outcome");w.store.reconcile(job,outcome,request.getString("note"),request.optBoolean("verified"));if(Set.of("unsent","image_only").contains(outcome))repository.resolveUnsent(id,job);else if(outcome.equals("complete"))repository.resolveConfirmed(id,job);});}
    @Scheduled(fixedDelay=1000) public void tick() {
        if(!enabled||dispatcher==null)return;
        if(windowExpired()) {
            if(!deadlineStopped){deadlineStopped=true;pauseAll();repository.event("_global","deadline","window_closed","用户指定的开发窗口已结束；生产1.7.1未改动。请等待下一次明确继续命令。");writeHandoff();}
            return;
        }
        for(PlatformWorker w:workers.values()){w.runner.checkScheduledDeadline();w.finishManualClaims();}
        dispatcher.clock=clock;dispatcher.tick();
    }
    private void writeHandoff() {
        try{Path p=Path.of("..","outputs","开发窗口截止交接.json");Files.createDirectories(p.toAbsolutePath().getParent());Files.writeString(p,new JSONObject(status()).put("message","到时暂停；禁止自动继续开发或切换生产").toString(2));}
        catch(Exception ignored){/* The persisted event remains authoritative if the report cannot be written. */}
    }
    @PreDestroy public void close(){workers.values().forEach(PlatformWorker::stop);for(PlatformWorker w:workers.values())try{w.close();}catch(Exception ignored){}}
}
