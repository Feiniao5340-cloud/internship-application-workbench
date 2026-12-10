package com.getjobs.worker.boss;

import com.getjobs.application.service.AiService;
import org.json.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** A text-only classifier. It never receives browser control or permission to send messages. */
@Service
public class InternshipModel {
    private record RuntimeOverride(String provider, String model, String apiBase, String apiKey,
                                   String cliExecutable, String cliArgs, boolean fastMode) {}

    private final AiService api;
    @Value("${internship.model-provider:api}") private String provider = "api";
    @Value("${internship.model-name:}") private String modelName = "";
    @Value("${internship.codex-model:}") private String codexModel = "";
    @Value("${internship.codex-fast-mode:false}") private boolean fastMode = false;
    @Value("${internship.cli-executable:}") private String cliExecutable = "";
    @Value("${internship.codex-executable:}") private String executable = "";
    @Value("${internship.cli-args:}") private String cliArgs = "";
    @Value("${internship.model-timeout-seconds:180}") private int timeout = 180;
    @Value("${internship.model-proxy:}") private String proxy = "";
    private volatile RuntimeOverride override;
    private volatile long configGeneration;
    private volatile String state = "尚未测试模型连接";
    private volatile boolean ready;

    public InternshipModel(AiService api) { this.api = api; }

    private String effectiveProvider(RuntimeOverride o) {
        if (o != null && o.provider != null && !o.provider.isBlank()) return UniversalCliModel.normalizeProvider(o.provider);
        String envProvider = System.getenv("WORKBENCH_MODEL_PROVIDER");
        String raw = (envProvider != null && !envProvider.isBlank()) ? envProvider : provider;
        return UniversalCliModel.normalizeProvider(raw);
    }

    private String effectiveProvider() { return effectiveProvider(this.override); }

    private String effectiveModelName(RuntimeOverride o) {
        String p = effectiveProvider(o);
        if (o != null) {
            if (o.model != null && !o.model.isBlank()) return o.model.trim();
            return "api".equals(p) ? "API配置" : p + "默认模型";
        }
        String envApiModel = System.getenv("WORKBENCH_API_MODEL");
        String envCliModel = System.getenv("WORKBENCH_CLI_MODEL");
        if ("api".equals(p) && envApiModel != null && !envApiModel.isBlank()) return envApiModel.trim();
        if (envCliModel != null && !envCliModel.isBlank()) return envCliModel.trim();
        if (modelName != null && !modelName.isBlank()) return modelName.trim();
        if (codexModel != null && !codexModel.isBlank()) return codexModel.trim();
        return "api".equals(p) ? "API配置" : p + "默认模型";
    }

    private String rawConfiguredModel(RuntimeOverride o) {
        if (o != null) return o.model == null ? "" : o.model.trim();
        String p = effectiveProvider(null);
        String envApiModel = System.getenv("WORKBENCH_API_MODEL");
        String envCliModel = System.getenv("WORKBENCH_CLI_MODEL");
        if ("api".equals(p) && envApiModel != null && !envApiModel.isBlank()) return envApiModel.trim();
        if (envCliModel != null && !envCliModel.isBlank()) return envCliModel.trim();
        if (modelName != null && !modelName.isBlank()) return modelName.trim();
        return codexModel == null ? "" : codexModel.trim();
    }

    private String rawConfiguredModel() { return rawConfiguredModel(this.override); }

    private String effectiveApiBase(RuntimeOverride o) {
        if (o != null && o.apiBase != null) return o.apiBase.trim();
        String envBase = System.getenv("WORKBENCH_API_BASE");
        if (envBase != null && !envBase.isBlank()) return envBase.trim();
        return ModelRuntimeConfig.readLauncherJson(ModelRuntimeConfig.launcherConfigPath()).optString("apiBase", "https://api.openai.com/v1");
    }

    private String effectiveApiBase() { return effectiveApiBase(this.override); }

    private String effectiveApiKey(RuntimeOverride o) {
        if (o != null && o.apiKey != null) return o.apiKey;
        String envKey = System.getenv("WORKBENCH_API_KEY");
        if (envKey != null && !envKey.isBlank()) return envKey;
        return ModelRuntimeConfig.readPersistedApiKey(ModelRuntimeConfig.launcherConfigPath());
    }

    private String effectiveApiKey() { return effectiveApiKey(this.override); }

    private String effectiveCliExecutable(RuntimeOverride o) {
        if (o != null) return o.cliExecutable == null ? "" : o.cliExecutable.trim();
        String envExec = System.getenv("WORKBENCH_CLI_EXECUTABLE");
        if (envExec != null && !envExec.isBlank()) return envExec.trim();
        if (cliExecutable != null && !cliExecutable.isBlank()) return cliExecutable.trim();
        return executable == null ? "" : executable.trim();
    }

    private String effectiveCliExecutable() { return effectiveCliExecutable(this.override); }

    private String effectiveCliArgs(RuntimeOverride o) {
        if (o != null) return o.cliArgs == null ? "" : o.cliArgs.trim();
        String envArgs = System.getenv("WORKBENCH_CLI_ARGS");
        if (envArgs != null && !envArgs.isBlank()) return envArgs.trim();
        return cliArgs == null ? "" : cliArgs.trim();
    }

    private String effectiveCliArgs() { return effectiveCliArgs(this.override); }

    private boolean effectiveFastMode(RuntimeOverride o) {
        return o != null ? o.fastMode : fastMode;
    }

    private boolean effectiveFastMode() { return effectiveFastMode(this.override); }

    public Map<String, Object> publicConfig() {
        RuntimeOverride o = this.override;
        JSONObject persisted = ModelRuntimeConfig.readLauncherJson(ModelRuntimeConfig.launcherConfigPath());
        String key = effectiveApiKey(o);
        boolean hasKey = !key.isBlank() || !persisted.optString("encryptedApiKey", "").isBlank();
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("provider", effectiveProvider(o));
        cfg.put("model", rawConfiguredModel(o));
        cfg.put("apiBase", effectiveApiBase(o));
        cfg.put("hasApiKey", hasKey);
        cfg.put("cliPath", effectiveCliExecutable(o));
        cfg.put("cliArgs", effectiveCliArgs(o));
        cfg.put("fastMode", effectiveFastMode(o));
        cfg.put("detectedClis", ModelRuntimeConfig.detectLocalClis());
        return cfg;
    }

    public synchronized Map<String, Object> updateRuntimeConfig(JSONObject update, Path configPath, boolean persist) {
        JSONObject existing = persist ? ModelRuntimeConfig.readLauncherJson(configPath) : new JSONObject();
        Map<String, Object> saved = ModelRuntimeConfig.validateAndSave(
                configPath, update, effectiveApiKey(), existing.optString("encryptedApiKey", ""), persist);
        this.override = new RuntimeOverride(
                (String) saved.get("provider"),
                (String) saved.get("model"),
                (String) saved.get("apiBase"),
                (String) saved.get("plainApiKey"),
                (String) saved.get("cliPath"),
                (String) saved.get("cliArgs"),
                Boolean.TRUE.equals(saved.get("fastMode"))
        );
        this.configGeneration++;
        this.ready = false;
        this.state = "模型配置已更新，请点击“测试模型连接”验证";
        return publicConfig();
    }

    public Map<String, Object> discoverModels(JSONObject request) {
        String p = request != null && !request.optString("provider", "").isBlank() ? request.optString("provider") : effectiveProvider();
        String cli = request != null && request.has("cliPath") ? request.optString("cliPath", "") : effectiveCliExecutable();
        String base = request != null && !request.optString("apiBase", "").isBlank() ? request.optString("apiBase") : effectiveApiBase();
        String key = request != null && !request.optString("apiKey", "").isBlank() ? request.optString("apiKey") : effectiveApiKey();
        return ModelRuntimeConfig.discoverModels(p, cli, base, key, proxy);
    }

    public Map<String, Object> status() {
        RuntimeOverride o = this.override;
        String p = effectiveProvider(o);
        String modeLabel = switch (p) {
            case "api" -> "通用API";
            case "antigravity" -> "Antigravity订阅CLI";
            case "claude" -> "Claude订阅CLI";
            case "gemini" -> "Gemini订阅CLI";
            case "codex" -> effectiveFastMode(o) ? "Codex Fast" : "Codex CLI";
            case "custom-cli" -> "自定义本地CLI";
            default -> p;
        };
        return Map.of(
                "provider", p,
                "model", effectiveModelName(o),
                "ready", ready,
                "message", state,
                "speed", modeLabel
        );
    }

    protected String request(String prompt, BooleanSupplier stopped) throws Exception {
        RuntimeOverride o = this.override;
        String p = effectiveProvider(o);
        if (UniversalCliModel.isCliProvider(p)) {
            return UniversalCliModel.run(p, effectiveCliExecutable(o), rawConfiguredModel(o), effectiveCliArgs(o),
                    effectiveFastMode(o), proxy, timeout, prompt, stopped);
        }
        return apiRequest(o, prompt, stopped);
    }

    static boolean transientNetworkFailure(Exception e) {
        return e instanceof java.util.concurrent.TimeoutException
                || (e instanceof ModelFailure && String.valueOf(e.getMessage()).contains("网络"))
                || processFailure(e.toString(), 1).contains("网络");
    }

    protected void reconnectWait(BooleanSupplier stopped, int failures) throws InterruptedException {
        for (int i = 0; i < Math.min(120, 20 * failures) && !stopped.getAsBoolean(); i++) Thread.sleep(250);
    }

    private static final int MAX_NETWORK_RETRIES = 4;

    public String classify(String prompt, BooleanSupplier stopped) {
        int failures = 0;
        long gen = this.configGeneration;
        while (true) try {
            if (stopped.getAsBoolean()) throw new InterruptedException("模型任务已暂停");
            String answer = PortableModelApi.extractJson(request(prompt, stopped));
            new JSONObject(answer);
            if (this.configGeneration == gen) {
                ready = true;
                state = "模型连接正常";
            }
            return answer;
        } catch (Exception e) {
            if (this.configGeneration == gen) ready = false;
            if (!stopped.getAsBoolean() && transientNetworkFailure(e) && failures < MAX_NETWORK_RETRIES) {
                state = "模型网络波动，正在自动重连（第" + (++failures) + "/" + MAX_NETWORK_RETRIES + "次），未执行新的投递";
                try { reconnectWait(stopped, failures); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("模型重连已取消", interrupted);
                }
                continue;
            }
            state = stopped.getAsBoolean() ? "模型任务已暂停"
                    : e instanceof ModelFailure ? e.getMessage()
                    : e instanceof IllegalStateException && e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage()
                    : e instanceof java.util.concurrent.TimeoutException ? "模型响应超时，请稍后重试或检查网络"
                    : e instanceof org.json.JSONException ? "模型返回数据不符合JSON约定，未执行投递"
                    : "模型调用失败，请检查本机程序和网络";
            throw new IllegalStateException(state, e);
        }
    }

    private String apiRequest(RuntimeOverride o, String prompt, BooleanSupplier stopped) {
        String key = effectiveApiKey(o);
        String base = effectiveApiBase(o);
        String model = rawConfiguredModel(o);
        String p = effectiveProvider(o);
        if (!"api".equals(p)) throw new IllegalArgumentException("模型来源无效");
        boolean persistedApi = "api".equals(UniversalCliModel.normalizeProvider(
                ModelRuntimeConfig.readLauncherJson(ModelRuntimeConfig.launcherConfigPath()).optString("provider", "")));
        if (base != null && !base.isBlank() && (o != null || System.getenv("WORKBENCH_API_BASE") != null || persistedApi)) {
            return PortableModelApi.send(base, key, model, prompt, timeout, proxy, stopped);
        }
        if (api == null) throw new IllegalStateException("请先在页面“模型接入配置”中配置模型API地址或本机订阅CLI");
        return api.sendRequest(prompt);
    }

    public Map<String, Object> check(BooleanSupplier stopped) {
        // Entirely fictional capability probe, independent of any saved user's profile.
        JSONObject c = InternshipPolicy.defaults().put("confirmed", true)
                .put("resumeText", "虚构测试人物：完成过示例库存数据清洗与图表练习。")
                .put("targetDirections", "库存数据分析实习").put("excludedDirections", "装卸搬运执行");
        JSONObject j = new JSONObject().put("title", "库存数据分析实习生").put("salary", "240元/天")
                .put("jd", "负责库存数据清洗与图表制作，招募数据分析实习生，不承担装卸搬运。");
        JSONObject result = InternshipPolicy.evaluate(c, j, classify(InternshipPolicy.prompt(c, j), stopped));
        JSONObject negativeJob = new JSONObject(j.toString()).put("title", "仓库作业实习生")
                .put("jd", "负责装卸搬运执行，不涉及数据分析。招募仓库作业实习生。");
        JSONObject negative = InternshipPolicy.evaluate(c, negativeJob, classify(InternshipPolicy.prompt(c, negativeJob), stopped));
        if (!result.optString("decision").equals("apply") || !negative.optString("decision").equals("skip")) {
            ready = false;
            state = "模型连接已返回，但岗位判断校验未通过";
        }
        return Map.of("connection", status(), "sample", result.toMap(), "negativeSample", negative.toMap());
    }

    /** Windows child handles may briefly retain stderr after exit. Cleanup must not replace a result or its real failure. */
    static void cleanupRun(Path run, Path... files) {
        for (Path file : files) try { Files.deleteIfExists(file); } catch (java.io.IOException ignored) { /* Private run file; never publish or log its contents. */ }
        // Remove only this empty run directory, never recursively delete model output.
        try { Files.deleteIfExists(run); } catch (java.io.IOException ignored) {}
    }

    static class ModelFailure extends IllegalStateException { ModelFailure(String message) { super(message); } }

    static String readErrorTail(Path errors) throws java.io.IOException {
        if (!Files.isRegularFile(errors)) return "";
        try (var input = Files.newInputStream(errors)) {
            input.skipNBytes(Math.max(0, Files.size(errors) - 16384));
            return new String(input.readNBytes(16384), StandardCharsets.UTF_8);
        }
    }

    /** Return only controlled messages, never stderr containing prompts, credentials or local paths. */
    static String processFailure(String detail, int exit) {
        String text = detail == null ? "" : detail.toLowerCase(Locale.ROOT);
        if (text.matches("(?s).*(usage limit|rate.limit|quota|too many requests|\\b429\\b).*")) return "模型额度或请求频率已达上限，请等待恢复";
        if (text.matches("(?s).*(unauthorized|not logged in|authentication|token expired|refresh.token|\\b401\\b).*")) return "模型登录失效，请重新登录所选模型工具或检查密钥";
        if (text.matches("(?s).*(unsupported model|model.not.found|model[^\\n]*does not exist|invalid[^\\n]*service.tier).*")) return "模型名称或参数不可用，请检查模型配置";
        if (text.matches("(?s).*(stream disconnected|connection|reconnecting|tls|dns|timed out|network|unexpected.eof|\\b50[234]\\b).*")) return "模型网络连接中断，请检查网络或代理后重试";
        return "模型程序未返回有效结果（退出码" + exit + "），未执行投递";
    }

    static JSONObject schema() {
        JSONObject properties = new JSONObject();
        properties.put("decision", new JSONObject().put("type", "string").put("enum", List.of("apply", "skip", "review")));
        for (String k : List.of("category", "reason")) properties.put(k, new JSONObject().put("type", "string"));
        properties.put("confidence", new JSONObject().put("type", "number"));
        properties.put("matchScore", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 100));
        for (String k : List.of("jdEvidence", "resumeEvidence", "unknowns", "constraintViolations"))
            properties.put(k, new JSONObject().put("type", "array").put("items", new JSONObject().put("type", "string")));
        return new JSONObject().put("type", "object").put("properties", properties)
                .put("required", new JSONArray(properties.keySet())).put("additionalProperties", false);
    }
}
