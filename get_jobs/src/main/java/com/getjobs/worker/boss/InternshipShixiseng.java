package com.getjobs.worker.boss;

import com.microsoft.playwright.*;
import com.getjobs.worker.manager.BackgroundBrowserPages;
import org.json.*;
import org.springframework.stereotype.Service;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.*;

/** Native website workflow. All browser calls run on the manager's Playwright thread. */
@Service
public class InternshipShixiseng {
    static final String HOME="https://www.shixiseng.com/";
    private final InternshipStore store;
    private Page page;
    private InternshipJobWatchdog jobWatchdog;
    public void setJobWatchdog(InternshipJobWatchdog guard){jobWatchdog=guard;}
    public void resetAfterBrowserRecovery(){page=null;}
    private volatile Map<String,Object> session=Map.of("loggedIn",false,"message","请在专用Chrome登录实习僧");
    @org.springframework.beans.factory.annotation.Autowired(required=false) private InternshipFailureNotifier notifier;
    public InternshipShixiseng(InternshipStore store) {this.store=store;}
    public Map<String,Object> status() {Map<String,Object> state=new LinkedHashMap<>(session);state.put("liveSubmissionVerified",store.shixisengState().optBoolean("liveSubmissionVerified"));return state;}
    public Map<String,Object> diagnostic(Page boss) {
        Page p=page(boss);String url=p.url();
        if(!url.split("\\?")[0].equals(HOME)&&!validUrl(url)&&!url.startsWith(HOME+"interns?"))
            return Map.of("message","当前页面不是实习僧公开岗位页，未读取内容");
        String body=text(p,"body");
        return Map.of("url",url,"title",p.title(),"cards",p.locator(".intern-content-href,.intern-wrap").count(),
                "content",body.substring(0,Math.min(body.length(),4500)),
                "controls",p.locator("input,select,button,[role=dialog],[class*=resume],[class*=deliver],[class*=supplement]").evaluateAll("els=>els.filter(e=>e.getClientRects().length).slice(-70).map(e=>({tag:e.tagName,cls:e.className,type:e.type,name:e.name,checked:e.checked,text:e.innerText?.slice(0,900),options:e.tagName==='SELECT'?Array.from(e.options).map(o=>({value:o.value,text:o.text,selected:o.selected})):undefined}))"),
                "nodes",p.locator(".intern-content-href,.intern-wrap,a[href*='/intern/']").evaluateAll("els=>els.slice(0,6).map(e=>({tag:e.tagName,attrs:Array.from(e.attributes).map(a=>[a.name,a.value]),text:e.innerText.slice(0,180)}))"));
    }
    public Map<String,Object> inspectJob(Page boss,String url) {
        if(!validUrl(url))throw new IllegalArgumentException("仅允许读取实习僧真实岗位详情");
        Page p=page(boss);p.navigate(url);readJob(p,url);return diagnostic(boss);
    }
    Page page(Page boss) {
        if(page==null||page.isClosed()) {page=BackgroundBrowserPages.create(boss.context());page.setDefaultTimeout(8000);page.setDefaultNavigationTimeout(25000);}
        return page;
    }
    static boolean validUrl(String url) {return url.matches("https://www\\.shixiseng\\.com/intern/inn_[A-Za-z0-9]+(?:\\?.*)?");}
    static String text(Page p,String selector) {
        Locator items=p.locator(selector);return items.count()==0?"":items.first().innerText().trim();
    }
    static boolean loggedIn(Page p) {return p.locator(".logined .mine").all().stream().anyMatch(Locator::isVisible)&&!text(p,".logined .nickname").isBlank();}
    public Map<String,Object> checkSession(Page boss) {
        Page p=page(boss);p.navigate(HOME);
        try {p.locator(".login-status").first().waitFor();p.waitForTimeout(1000);}catch(PlaywrightException ignored) {}
        boolean logged=loggedIn(p);
        session=Map.of("loggedIn",logged,"account",logged?text(p,".logined .nickname"):"","persistent",true,
                "message",logged?"实习僧已登录，使用本机专用Chrome持久会话":"请在专用Chrome手动登录实习僧，再点击检查登录态");
        return session;
    }
    static void checkPage(Page p) {
        String body=text(p,"body");
        if(p.url().contains("/login")||body.matches("(?is)^.*(403 Forbidden|访问被拒绝|访问受限|请完成验证|安全验证|滑动验证).*$"))
            throw new IllegalStateException("实习僧要求登录或验证，请在专用Chrome处理；未提交简历");
        if(body.matches("(?s).*(今日|今天|当日).*(投递|简历).*(上限|用完|用尽).*"))
            throw new IllegalStateException("实习僧提示当日投递上限，今天不再提交");
    }
    static List<String> urls(Page p) {
        LinkedHashSet<String> found=new LinkedHashSet<>();
        Object raw=p.locator("a[href*='/intern/inn_'],.intern-content-href[point-id],.intern-wrap[data-intern-id]")
                .evaluateAll("els=>els.map(e=>e.href||('https://www.shixiseng.com/intern/'+(e.getAttribute('point-id')||e.getAttribute('data-intern-id')||'')))");
        for(Object value:(List<?>)raw) {String url=value.toString().split("\\?")[0];if(validUrl(url))found.add(url);}
        return new ArrayList<>(found);
    }
    static JSONObject readJob(Page p,String url) {
        if(!validUrl(url))throw new IllegalArgumentException("实习僧岗位链接无效");
        checkPage(p);p.locator(".job_part .job_detail").first().waitFor();
        String jd=String.join("\n",p.locator(".job_part .job_detail").allInnerTexts()).trim();
        String schedule=String.join(" · ",p.locator(".job_week,.job_time,.job_academic").allInnerTexts());
        return new JSONObject().put("platform","shixiseng").put("url",url.split("\\?")[0])
                .put("title",text(p,".new_job_name > span")).put("company",text(p,".com-name"))
                .put("city",text(p,".job_position")).put("salary",text(p,".job_money"))
                .put("employmentType","实习").put("jd",jd+"\n"+schedule).put("deliveryMethod","native-resume");
    }
    public void collect(JSONObject c,Page boss,BooleanSupplier stopped,Consumer<JSONObject> accept,Consumer<String> progress) {
        Page list=page(boss);Set<String> seen=InternshipRunner.resumedUrls(c);List<String> sources=new ArrayList<>();
        if(c.getString("source").equals("recommend"))sources.add(HOME);
        else for(Object word:c.getJSONArray("keywords"))sources.add(HOME+"interns?type=intern&keyword="+URLEncoder.encode(word.toString(),StandardCharsets.UTF_8));
        int count=0;Set<String> exhausted=new HashSet<>();
        for(int pageNo=1;InternshipPolicy.refreshAllowed(c,pageNo-1)&&!stopped.getAsBoolean()&&exhausted.size()<sources.size();pageNo++)for(String source:sources) {
            if(exhausted.size()==sources.size())break;
            if(exhausted.contains(source))continue;
            if(count>=c.getInt("maxScan"))return;
            if(jobWatchdog!=null)jobWatchdog.begin(source);
            int page=source.equals(HOME)?pageNo:store.listingPage(source,c);
            if(source.equals(HOME)&&pageNo>1){list.evaluate("window.scrollBy(0,window.innerHeight)");list.waitForTimeout(1000);}
            else list.navigate(source.equals(HOME)?HOME:source+"&page="+page);checkPage(list);
            try {list.locator(".intern-content-href,.intern-wrap,a[href*='/intern/inn_']").first().waitFor();}catch(PlaywrightException ignored) {}
            List<String> jobs=urls(list);
            for(int wait=0;jobs.isEmpty()&&wait<40&&!stopped.getAsBoolean();wait++) {list.waitForTimeout(250);jobs=urls(list);}
            if(jobs.isEmpty()&&text(list,"body").matches("(?s).*(暂无.*职位|没有找到.*职位|未找到.*职位).*")){exhausted.add(source);store.advanceListing(source,c,1);continue;}
            if(jobs.isEmpty())throw new IllegalStateException("实习僧未读取到真实岗位列表，请检查登录或筛选条件");
            int fresh=0;
            for(String url:jobs) {
                if(stopped.getAsBoolean()||count>=c.getInt("maxScan"))return;
                if(!seen.add(url)||store.blocksRetry(store.get(InternshipPolicy.hash(url))))continue;
                fresh++;
                String tail=url.substring(url.lastIndexOf('/')+1);Locator cardLink=list.locator("a[href*='"+tail+"'],[point-id='"+tail+"'],[data-intern-id='"+tail+"']").first();
                String cardSignature=cardLink.count()==0?"":(String)cardLink.evaluate("el=>(el.closest('.intern-wrap,.intern-content')||el.parentElement).innerText");
                if(!cardSignature.isBlank()&&store.reuseListingCard("sxs:"+cardSignature,c))continue;
                if(jobWatchdog!=null)jobWatchdog.begin(url);
                Page detail=BackgroundBrowserPages.create(list.context());detail.setDefaultTimeout(8000);detail.setDefaultNavigationTimeout(25000);
                try {
                    detail.navigate(url);JSONObject job=readJob(detail,url);if(!cardSignature.isBlank())store.rememberListingCard("sxs:"+cardSignature,InternshipPolicy.hash(url));
                    if(!InternshipPolicy.formalReason(job).isBlank()) {accept.accept(job);continue;}
                    progress.accept("实习僧：读取并判断第 "+(++count)+" 个候选 · "+job.optString("title"));accept.accept(job);
                } catch(PlaywrightException|IllegalStateException error) {
                    if(jobWatchdog!=null&&jobWatchdog.expired())throw error;
                    if(InternshipJobWatchdog.attentionRequired(error.getMessage())||String.valueOf(error.getMessage()).matches("(?s).*(上限|额度|用尽).*"))throw error;
                    if(stopped.getAsBoolean())return;
                    store.recordReadFailure(url,"岗位读取失败，已跳过，继续后续候选");
                    if(jobWatchdog!=null&&jobWatchdog.abnormal()>=6)throw new InternshipJobWatchdog.DiagnosisRequired();
                } finally {if(jobWatchdog==null||!jobWatchdog.expired()){if(jobWatchdog!=null)jobWatchdog.begin("岗位页面清理");detail.close();}}
                for(int wait=0;wait<c.getInt("intervalSeconds")*5&&!stopped.getAsBoolean();wait++)list.waitForTimeout(200);
            }
            if(fresh==0){exhausted.add(source);store.advanceListing(source,c,1);}
            else if(!source.equals(HOME))store.advanceListing(source,c,page+1);
        }
        if(exhausted.size()==sources.size())store.listingExhausted();
    }
    public Map<String,Object> openJob(Page boss,JSONObject expected) {
        if(!validUrl(expected.optString("url")))throw new IllegalArgumentException("岗位链接无效");
        Page p=page(boss);p.navigate(expected.getString("url"));p.bringToFront();
        JSONObject actual=readJob(p,expected.getString("url"));
        return Map.of("opened",true,"verified",same(expected,actual),"message","已在专用Chrome打开实习僧原岗位，未提交简历");
    }
    static boolean same(JSONObject a,JSONObject b) {
        for(String field:List.of("title","company","city","salary","jd"))
            if(a.optString(field).isBlank()||!a.optString(field).replaceAll("\\s+","").equals(b.optString(field).replaceAll("\\s+","")))return false;
        return true;
    }
    static void prepareNativeForm(JSONObject c,Page p,Locator dialog) {
        if(!java.util.Set.of("attachment","online").contains(c.optString("shixisengResumeType"))
                ||c.optString("shixisengPeriod").isBlank()||c.optInt("shixisengDays",0)<1)
            throw new IllegalStateException("请先保存自己的简历类型、实习时长与每周出勤天数，未提交");
        String type=c.optString("shixisengResumeType","attachment").equals("attachment")?"附件简历":"在线简历";
        Locator rows=dialog.locator(".user-resume").filter(new Locator.FilterOptions().setHasText(type));
        if(rows.count()!=1)throw new IllegalStateException("实习僧未找到唯一的"+type+"，未提交");
        Locator chinese=rows.locator(".right-item__left").filter(new Locator.FilterOptions().setHasText(java.util.regex.Pattern.compile("^中文[：:].*")));
        if(chinese.count()!=1)throw new IllegalStateException("实习僧中文简历选项不唯一，未提交");
        chinese.click();
        if(rows.locator(".right-item__img img[src*='radio-choosed']").count()!=1)throw new IllegalStateException("实习僧所选简历未确认，未提交");
        String arrival=c.optString("shixisengArrival");if(arrival.isBlank())throw new IllegalStateException("请保存实习僧到岗时间，未提交");
        selectNativeOption(p,dialog,"到岗时间",arrival);
        selectNativeOption(p,dialog,"实习时长",c.getString("shixisengPeriod"));
        selectNativeOption(p,dialog,"每周出勤",c.getInt("shixisengDays")+"天");
    }
    static String nativeLabel(String value) {return value.trim().replace("一周","1周").replace("两周","2周");}
    static void selectNativeOption(Page p,Locator dialog,String label,String value) {
        Locator input=dialog.locator(".complete-info__item").filter(new Locator.FilterOptions().setHasText(label)).locator("input");
        if(input.count()!=1)throw new IllegalStateException("实习僧"+label+"控件不唯一，未提交");
        if(nativeLabel(input.inputValue()).equals(nativeLabel(value)))return;
        input.click();
        Locator option=p.locator(".el-select-dropdown__item");
        List<Locator> visible=List.of();
        for(int wait=0;wait<20;wait++) {
            visible=option.all().stream().filter(l->l.isVisible()&&nativeLabel(l.innerText()).equals(nativeLabel(value))).toList();
            if(visible.size()==1)break;p.waitForTimeout(100);
        }
        if(visible.size()!=1)throw new IllegalStateException("实习僧"+label+"无法选择已保存值："+value+"，未提交");
        visible.getFirst().click();if(!nativeLabel(input.inputValue()).equals(nativeLabel(value)))throw new IllegalStateException("实习僧"+label+"保存未确认，未提交");
    }
    public boolean deliver(JSONObject c,String id,JSONObject entry,Page boss,BooleanSupplier stopped) {
        if(!c.optBoolean("shixisengResumeConfirmed"))throw new IllegalStateException("请先登录并核对实习僧站内简历，再确认允许使用该简历投递");
        if(!validUrl(entry.getJSONObject("job").optString("url")))throw new IllegalArgumentException("实习僧岗位链接无效");
        String today=LocalDate.now(InternshipSchedule.ZONE).toString();
        if(today.equals(store.shixisengState().optString("quotaDate")))throw new IllegalStateException("实习僧今日已达投递上限");
        Page p=page(boss);p.navigate(entry.getJSONObject("job").getString("url"));checkPage(p);
        if(!loggedIn(p))throw new IllegalStateException("实习僧未登录，请在专用Chrome登录；未提交简历");
        if(!same(entry.getJSONObject("job"),readJob(p,p.url())))throw new IllegalStateException("实习僧岗位信息已变化，请重新判断；未提交简历");
        List<Locator> apply=applyButtons(p);
        for(int wait=0;apply.isEmpty()&&wait<20&&!stopped.getAsBoolean();wait++){p.waitForTimeout(250);apply=applyButtons(p);}
        boolean historicalBadge=p.locator(".resume_apply").all().stream().anyMatch(l->l.isVisible()&&l.innerText().trim().equals("已投递"));
        if(historicalBadge&&apply.isEmpty()) {
            entry.put("status","complete").put("nativeResumeConfirmed",true).put("alreadySubmittedOnPlatform",true);store.save(id,entry);return false;
        }
        if(stopped.getAsBoolean())return false;
        if(apply.isEmpty())throw new IllegalStateException("未找到可用的站内投递按钮，未点击、未提交");
        // Desktop/sticky copies belong to the same verified job; click just one.
        Locator action=apply.getFirst();
        boolean oldButton=action.innerText().replaceAll("\\s+","").equals("已投递");
        long noticeBaseline=InternshipNativeSites.successNotices(p);
        int appliedBaseline=visibleAppliedCount(p);
        entry.put("status","native_attempted").put("nativeClickAttemptAt",Instant.now().toString());store.save(id,entry);
        java.util.concurrent.atomic.AtomicInteger requests=new java.util.concurrent.atomic.AtomicInteger();
        Consumer<Request> requestProbe=request->requests.incrementAndGet();
        p.onRequest(requestProbe);
        try {
            deliveryStage(id,entry,"准备点击投递");action.click();deliveryStage(id,entry,"已点击投递，等待表单或回执");
            boolean confirmedDialog=false,sawDialog=false;
            for(int i=0;i<100&&!stopped.getAsBoolean();i++) {
                checkPage(p);
                int appliedNow=visibleAppliedCount(p);boolean newAppliedState=appliedNow>0;
                if(freshReceipt(appliedBaseline,appliedNow,noticeBaseline,InternshipNativeSites.successNotices(p))) {
                    deliveryStage(id,entry,"已核实本次新增投递结果");entry.remove("lastDeliveryIssue");entry.remove("alreadySubmittedOnPlatform");entry.put("status","complete").put("nativeResumeConfirmed",true);store.save(id,entry);
                    store.saveShixisengState(store.shixisengState().put("liveSubmissionVerified",true).put("verifiedAt",Instant.now().toString()).put("verifiedRecord",id));return true;
                }
                List<Locator> dialogs=p.locator(".el-dialog,[role=dialog]").all().stream().filter(Locator::isVisible).toList();
                if(!dialogs.isEmpty())sawDialog=true;
                if(oldButton&&i>=9&&!sawDialog&&requests.get()==0&&newAppliedState) {
                    // A historical badge with no network request or form is a no-op,
                    // not a new submission and not an uncertain upload.
                    entry.put("status","complete").put("nativeResumeConfirmed",true).put("alreadySubmittedOnPlatform",true)
                            .put("nativeNoOpEvidence",new JSONObject().put("networkRequests",0).put("dialogSeen",false).put("at",Instant.now().toString()));
                    store.save(id,entry);return false;
                }
                if(!confirmedDialog&&dialogs.size()==1) {
                    Locator dialog=dialogs.getFirst();
                    if(dialog.locator(".common-deliver").count()==1) {
                        deliveryStage(id,entry,"填写简历及到岗信息");prepareNativeForm(c,p,dialog);deliveryStage(id,entry,"简历及到岗信息已确认");
                        if(stopped.getAsBoolean())return false;
                        Locator submit=dialog.locator(".common-deliver__footer .btn").filter(new Locator.FilterOptions().setHasText(java.util.regex.Pattern.compile("^\\s*确认投递\\s*$")));
                        if(submit.count()!=1)throw new IllegalStateException("实习僧最终确认入口不唯一，未提交");
                        entry.put("nativeForm",new JSONObject().put("resumeType",c.optString("shixisengResumeType","attachment")).put("arrival",c.optString("shixisengArrival")).put("period",c.optString("shixisengPeriod","3-6个月")).put("days",c.optInt("shixisengDays",5)));
                        store.save(id,entry);deliveryStage(id,entry,"准备点击最终确认");submit.click();confirmedDialog=true;entry.put("nativeConfirmClickAt",Instant.now().toString());deliveryStage(id,entry,"已点击最终确认，等待本次回执");
                    }
                    if(!confirmedDialog&&dialog.locator("input[type=radio]:checked,.el-radio.is-checked").count()>0) {
                        Locator submit=dialog.locator("button").filter(new Locator.FilterOptions().setHasText(java.util.regex.Pattern.compile("^(确认投递|确定投递|投递简历|投递)$")));
                        if(submit.count()==1) {if(stopped.getAsBoolean())return false;deliveryStage(id,entry,"准备点击最终确认");submit.click();confirmedDialog=true;entry.put("nativeConfirmClickAt",Instant.now().toString());deliveryStage(id,entry,"已点击最终确认，等待本次回执");}
                    }
                }
                p.waitForTimeout(300);
            }
            throw new IllegalStateException("实习僧投递待核实；停留阶段："+entry.optString("nativeDeliveryStage","未确认")+"；未取得本次成功回执，该岗位继续锁定，禁止盲目重试");
        } catch(RuntimeException e) {
            entry.put("lastDeliveryIssue",e.getMessage());store.save(id,entry);
            if(e.getMessage()!=null&&e.getMessage().contains("当日投递上限")) {
                store.saveShixisengState(new JSONObject().put("quotaDate",today).put("reason",e.getMessage()));
                store.platformQuotaReached("shixiseng",today,e.getMessage());
            }
            throw e;
        } finally {p.offRequest(requestProbe);}
    }
    static boolean freshReceipt(int before,int after,long noticesBefore,long noticesAfter){return after>0&&(after>before||noticesAfter>noticesBefore);}
    private static int visibleAppliedCount(Page p){return (int)p.locator(".resume_apply").all().stream().filter(el->el.isVisible()&&el.innerText().replaceAll("\\s+","").equals("已投递")).count();}
    private void deliveryStage(String id,JSONObject entry,String label){
        JSONArray trace=entry.optJSONArray("nativeDeliveryTrace");if(trace==null)trace=new JSONArray();
        trace.put(new JSONObject().put("stage",label).put("at",Instant.now().toString()));entry.put("nativeDeliveryStage",label).put("nativeDeliveryTrace",trace);store.save(id,entry);
    }
    private static List<Locator> applyButtons(Page p) {
        return p.locator(".resume_apply").all().stream().filter(l->l.isVisible()&&l.isEnabled())
                .filter(l->{String label=l.innerText().replaceAll("\\s+","");return label.matches("投个简历|投递简历|立即投递|再次投递|重新投递")||label.equals("已投递")&&InternshipNativeSites.activeSubmissionControl(l);})
                .sorted(Comparator.comparing(l->l.innerText().replaceAll("\\s+","").equals("已投递"))).toList();
    }
}
