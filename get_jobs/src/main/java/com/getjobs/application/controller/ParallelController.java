package com.getjobs.application.controller;

import com.getjobs.worker.parallel.*;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@RestController
@RequestMapping("/api/v2")
public class ParallelController {
    private final ParallelWorkbench workbench;
    private final org.springframework.context.ConfigurableApplicationContext application;
    @org.springframework.beans.factory.annotation.Autowired private com.getjobs.application.service.BossResumeImageService images;
    public ParallelController(ParallelWorkbench workbench,org.springframework.context.ConfigurableApplicationContext application){this.workbench=workbench;this.application=application;}

    @GetMapping("/status") public Object status(){return workbench.status();}
    @GetMapping(value="/profile",produces=MediaType.APPLICATION_JSON_VALUE) public String profile(){return workbench.profile().toString();}

    @GetMapping("/resume-image") public Object resumeImage(){
        Map<String,Object> meta = new LinkedHashMap<>(images.getMetadata());
        if (Boolean.TRUE.equals(meta.get("exists"))) meta.put("previewUrl", "/api/v2/resume-image/content");
        return meta;
    }
    @GetMapping("/resume-image/content") public ResponseEntity<Resource> resumeImageContent() {
        var opt = images.getCurrentImage();
        if (opt.isEmpty()) return ResponseEntity.notFound().build();
        var info = opt.get();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(info.contentType()))
                .cacheControl(CacheControl.noStore())
                .body(new FileSystemResource(info.path()));
    }
    @DeleteMapping("/resume-image") public Object deleteImage() throws IOException {
        if (workbench.anyPlatformRunning()) throw new IllegalStateException("请等待各平台轮次结束后删除简历图片");
        var opt = images.getCurrentImagePath();
        if (opt.isPresent()) Files.deleteIfExists(opt.get());
        return Map.of("deleted", true, "exists", false);
    }
    @PostMapping("/resume-image") public Object uploadImage(@RequestParam("file") MultipartFile file) throws IOException {
        if (workbench.anyPlatformRunning()) throw new IllegalStateException("请等待各平台轮次结束后更换简历图片");
        images.save(file);
        Map<String,Object> res = new LinkedHashMap<>(images.getMetadata());
        res.put("saved", true);
        if (Boolean.TRUE.equals(res.get("exists"))) res.put("previewUrl", "/api/v2/resume-image/content");
        return res;
    }
    @PostMapping("/resume-text") public Map<String,String> extractResumeText(@RequestParam("file") MultipartFile file) throws Exception {
        if (file == null || file.isEmpty() || file.getSize() > 10 * 1024 * 1024)
            throw new IllegalArgumentException("文件为空或超过 10MB");
        String name = Objects.requireNonNullElse(file.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
        byte[] bytes = file.getBytes();
        String text;
        if (name.endsWith(".pdf")) {
            try (var pdf = Loader.loadPDF(bytes)) { text = new PDFTextStripper().getText(pdf); }
        } else if (name.endsWith(".docx")) {
            text = "";
            try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    if ("word/document.xml".equals(entry.getName())) {
                        byte[] xml = zip.readNBytes(4 * 1024 * 1024 + 1);
                        if (xml.length > 4 * 1024 * 1024) throw new IllegalArgumentException("Word 文档内容过大");
                        var factory = DocumentBuilderFactory.newInstance();
                        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
                        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                        var document = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
                        var nodes = document.getElementsByTagName("w:p");
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < nodes.getLength(); i++) sb.append(nodes.item(i).getTextContent()).append('\n');
                        text = sb.toString();
                        break;
                    }
                }
            }
        } else if (name.endsWith(".txt") || name.endsWith(".md")) {
            text = new String(bytes, StandardCharsets.UTF_8);
        } else {
            throw new IllegalArgumentException("仅支持 PDF、DOCX、TXT 或 Markdown 简历文件");
        }
        if (text.isBlank()) throw new IllegalArgumentException("未提取到文本（扫描版 PDF 请先转文字或手动粘贴）");
        if (text.length() > 50000) text = text.substring(0, 50000);
        return Map.of("text", text.trim(), "note", "已本地解析文本（未上传至任何网站或模型），请核对后再勾选确认并保存");
    }

    @PutMapping("/profile") public Object profile(@RequestBody String body){workbench.saveProfile(new JSONObject(body));return Map.of("saved",true,"effect","下一轮生效；当前轮使用启动快照");}
    @PutMapping("/platforms/{id}/config") public Object config(@PathVariable String id,@RequestBody String body){workbench.saveConfig(id,new JSONObject(body));return Map.of("saved",true);}
    @PostMapping("/platforms/{id}/start") public Object start(@PathVariable String id,@RequestBody String body){workbench.start(id,new JSONObject(body).optString("source","recommend"));return Map.of("queued",true);}
    @PostMapping("/platforms/{id}/benchmark") public Object benchmark(@PathVariable String id,@RequestBody String body){workbench.benchmark(id,new JSONObject(body).optString("source","search"));return Map.of("started",true,"scope","one-off-500");}
    @PostMapping("/platforms/{id}/pause") public Object pause(@PathVariable String id){workbench.pause(id);return Map.of("paused",true);}
    @PostMapping("/platforms/{id}/resume") public Object resume(@PathVariable String id){workbench.resume(id);return Map.of("resumed",true);}
    @PostMapping("/pause-all") public Object pauseAll(){workbench.pauseAll();return Map.of("paused",true);}
    @PutMapping("/schedule") public Object schedule(@RequestBody String body){workbench.enableSchedule(new JSONObject(body).getBoolean("enabled"));return workbench.status();}
    @GetMapping(value="/schedule-config",produces=MediaType.APPLICATION_JSON_VALUE) public String scheduleConfig(){return workbench.scheduleConfig().toString();}
    @PutMapping(value="/schedule-config",produces=MediaType.APPLICATION_JSON_VALUE) public String saveScheduleConfig(@RequestBody String body){return workbench.saveScheduleConfig(new JSONObject(body)).toString();}
    @GetMapping("/model-config") public Object modelConfig(){return workbench.modelConfig();}
    @PutMapping("/model-config") public Object saveModelConfig(@RequestBody String body){return workbench.saveModelConfig(new JSONObject(body));}
    @PostMapping("/model-options") public Object modelOptions(@RequestBody(required=false) String body){return workbench.discoverModels(body==null||body.isBlank()?new JSONObject():new JSONObject(body));}
    @PostMapping("/platforms/{id}/session") public Object session(@PathVariable String id){return workbench.checkSession(id);}
    @PostMapping("/platforms/{id}/browser-display") public Object browserDisplay(@PathVariable String id,@RequestBody String body){return workbench.browserDisplay(id,new JSONObject(body).getBoolean("visible"));}
    @GetMapping("/platforms/{id}/diagnostic") public Object diagnostic(@PathVariable String id,@RequestParam(required=false)String url){return workbench.diagnostic(id,url);}
    @GetMapping(value="/platforms/{id}/records",produces=MediaType.APPLICATION_JSON_VALUE) public String records(@PathVariable String id,@RequestParam(required=false)String round){return workbench.records(id,round).toString();}
    @GetMapping(value="/rounds",produces=MediaType.APPLICATION_JSON_VALUE) public String rounds(@RequestParam(required=false)String platform){return workbench.rounds(platform).toString();}
    @GetMapping(value="/events",produces=MediaType.APPLICATION_JSON_VALUE) public String events(){return workbench.events().toString();}
    @GetMapping(value="/daily-report",produces=MediaType.APPLICATION_JSON_VALUE) public String dailyReport(@RequestParam(required=false)String date) throws IOException {return workbench.dailyReport(date,false).toString();}
    @PostMapping(value="/daily-report/save",produces=MediaType.APPLICATION_JSON_VALUE) public String saveDailyReport(@RequestParam(required=false)String date) throws IOException {return workbench.dailyReport(date,true).toString();}
    @PostMapping("/model-check") public Object modelCheck(){return workbench.checkModel();}
    @PostMapping("/platforms/{id}/records/{job}/reassess") public Object reassess(@PathVariable String id,@PathVariable String job){workbench.reassess(id,job);return Map.of("started",true);}
    @PostMapping("/platforms/{id}/records/{job}/deliver") public Object deliver(@PathVariable String id,@PathVariable String job,@RequestBody String body){workbench.deliver(id,job,new JSONObject(body).optBoolean("acceptance"));return Map.of("started",true);}
    @PostMapping("/platforms/{id}/records/{job}/verify-receipt") public Object verifyReceipt(@PathVariable String id,@PathVariable String job,@RequestBody String body){return workbench.verifyReceipt(id,job,new JSONObject(body).getString("url"));}
    @PostMapping("/platforms/{id}/records/{job}/continue-native") public Object continueNative(@PathVariable String id,@PathVariable String job){workbench.continueNative(id,job);return Map.of("started",true,"scope","existing-conversation-only");}
    @PostMapping("/platforms/{id}/records/{job}/reconcile") public Object reconcile(@PathVariable String id,@PathVariable String job,@RequestBody String body){workbench.reconcile(id,job,new JSONObject(body));return Map.of("saved",true);}
    @PostMapping("/shutdown") public Object shutdown(){
        workbench.pauseAll();
        new Thread(()->{
            try{
                for(int i=0;i<20&&workbench.anyPlatformRunning();i++)Thread.sleep(250);
                Thread.sleep(250);
            }catch(InterruptedException e){Thread.currentThread().interrupt();}
            application.close();
        },"workbench-shutdown").start();
        return Map.of("stopping",true);
    }

    @ExceptionHandler({IllegalStateException.class,IllegalArgumentException.class,JSONException.class,DateTimeParseException.class})
    public ResponseEntity<?> error(Exception e){
        String msg = (e instanceof JSONException) ? "请求参数 JSON 格式错误或缺少必要字段"
                : (e instanceof DateTimeParseException) ? "日期格式无效，请使用 YYYY-MM-DD"
                : (e.getMessage() == null || e.getMessage().isBlank() ? "操作失败" : e.getMessage());
        return ResponseEntity.badRequest().body(Map.of("error", msg));
    }
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<?> payloadTooLarge(){
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(Map.of("error","上传文件超过大小限制（最大 10MB）"));
    }
    @ExceptionHandler(IOException.class)
    public ResponseEntity<?> ioError(IOException e){
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error","文件读写失败：" + (e.getMessage()==null?"请检查磁盘权限":e.getMessage())));
    }
}
