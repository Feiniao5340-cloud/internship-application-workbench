package com.getjobs.worker.boss;

import org.json.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Manages persisted launcher.json model configuration, OS-safe API key encryption,
 * local CLI auto-detection, and live model list discovery.
 */
public final class ModelRuntimeConfig {
    public static final Set<String> SUPPORTED_PROVIDERS = Set.of("api", "antigravity", "claude", "gemini", "codex", "custom-cli");
    private ModelRuntimeConfig() {}

    public static Path launcherConfigPath() {
        return Path.of("..", "config", "launcher.json").toAbsolutePath().normalize();
    }

    public static JSONObject readLauncherJson(Path path) {
        try {
            if (Files.isRegularFile(path)) {
                String raw = Files.readString(path, StandardCharsets.UTF_8);
                if (raw.startsWith("\uFEFF")) raw = raw.substring(1);
                if (!raw.isBlank()) return new JSONObject(raw);
            }
        } catch (Exception ignored) {}
        return new JSONObject();
    }

    public static Map<String, Object> validateAndSave(Path configPath, JSONObject update, String existingPlainApiKey,
                                                      String existingEncryptedApiKey, boolean allowPersist) {
        String provider = UniversalCliModel.normalizeProvider(update.optString("provider", "api"));
        if (!SUPPORTED_PROVIDERS.contains(provider)) {
            throw new IllegalArgumentException("不支持的模型接入方式：" + provider);
        }
        String model = update.optString("model", "").trim();
        if (!model.isBlank() && !model.matches("^[A-Za-z0-9_.:/@-]+$")) {
            throw new IllegalArgumentException("模型名称包含不支持的字符");
        }
        String apiBase = update.optString("apiBase", "").trim();
        String apiKeyInput = update.optString("apiKey", "");
        boolean clearApiKey = update.optBoolean("clearApiKey", false);
        String cliPath = update.optString("cliPath", "").trim();
        String cliArgs = update.optString("cliArgs", "").trim();
        boolean fastMode = update.optBoolean("fastMode", false);

        if (!cliArgs.isBlank()) UniversalCliModel.tokenizeArgs(cliArgs);
        if (!cliPath.isBlank() && (cliPath.contains("/") || cliPath.contains("\\")) && !Files.isRegularFile(Path.of(cliPath))) {
            throw new IllegalArgumentException("指定的本地 CLI 程序不存在：" + cliPath);
        }

        String effectivePlainKey = clearApiKey ? "" : (!apiKeyInput.isBlank() ? apiKeyInput : (existingPlainApiKey == null ? "" : existingPlainApiKey));
        if (!clearApiKey && effectivePlainKey.isBlank() && isWindows() && existingEncryptedApiKey != null && !existingEncryptedApiKey.isBlank()) {
            effectivePlainKey = decryptWindowsDpapi(existingEncryptedApiKey);
        }
        boolean hasSavedKey = !effectivePlainKey.isBlank() || (!clearApiKey && existingEncryptedApiKey != null && !existingEncryptedApiKey.isBlank());

        if ("api".equals(provider)) {
            String endpoint = PortableModelApi.endpoint(apiBase);
            URI uri = URI.create(endpoint);
            boolean local = PortableModelApi.isLocalHost(uri.getHost());
            if (PortableModelApi.detectProtocol(endpoint) != PortableModelApi.Protocol.GEMINI_GENERATE && model.isBlank()) {
                throw new IllegalArgumentException("API 模式请填写模型名称");
            }
            if (!local && !hasSavedKey) {
                throw new IllegalArgumentException("远程 HTTPS API 请填写自己的 API 密钥");
            }
        } else if ("custom-cli".equals(provider) && cliPath.isBlank()) {
            throw new IllegalArgumentException("自定义本地 CLI 模式请填写可执行程序路径或命令名");
        }

        String encryptedKeyToPersist = clearApiKey ? "" : (existingEncryptedApiKey == null ? "" : existingEncryptedApiKey);
        JSONObject existingJson = readLauncherJson(configPath);
        String resolvedApiBase = apiBase.isBlank() ? existingJson.optString("apiBase", "https://api.openai.com/v1") : apiBase;
        if (allowPersist) {
            try {
                JSONObject json = existingJson;
                if (!json.has("port")) {
                    int defaultPort = 9567;
                    try { defaultPort = Integer.parseInt(System.getProperty("server.port", "9567")); } catch (NumberFormatException ignored) {}
                    json.put("port", defaultPort);
                }
                if (!json.has("browserPath")) json.put("browserPath", "");
                json.put("provider", provider);
                json.put("model", model);
                json.put("apiBase", resolvedApiBase);
                json.put("cliPath", cliPath);
                json.put("codexPath", "codex".equals(provider) ? cliPath : "");
                json.put("cliArgs", cliArgs);
                json.put("fastMode", fastMode);

                if (clearApiKey) {
                    json.put("encryptedApiKey", "");
                    if (isMac()) deleteMacKeychainKey(configPath.getParent());
                    deleteUnixKeyFile(configPath.getParent());
                } else if (!apiKeyInput.isBlank()) {
                    if (isWindows()) {
                        encryptedKeyToPersist = encryptWindowsDpapi(apiKeyInput);
                        json.put("encryptedApiKey", encryptedKeyToPersist);
                    } else if (isMac() && writeMacKeychainKey(configPath.getParent(), apiKeyInput)) {
                        deleteUnixKeyFile(configPath.getParent());
                        json.put("encryptedApiKey", "");
                    } else {
                        writeUnixKeyFile(configPath.getParent(), apiKeyInput);
                        json.put("encryptedApiKey", "");
                    }
                }
                Files.createDirectories(configPath.getParent());
                Path tmp = configPath.resolveSibling(configPath.getFileName().toString() + ".tmp");
                Files.writeString(tmp, json.toString(2) + "\n", StandardCharsets.UTF_8);
                Files.move(tmp, configPath, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw new IllegalStateException("保存模型配置文件失败：" + e.getMessage(), e);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("provider", provider);
        result.put("model", model);
        result.put("apiBase", resolvedApiBase);
        result.put("plainApiKey", effectivePlainKey);
        result.put("encryptedApiKey", encryptedKeyToPersist);
        result.put("hasApiKey", !effectivePlainKey.isBlank() || !encryptedKeyToPersist.isBlank());
        result.put("cliPath", cliPath);
        result.put("cliArgs", cliArgs);
        result.put("fastMode", fastMode);
        return result;
    }

    public static Map<String, Object> discoverModels(String providerRaw, String cliPath, String apiBase, String apiKey, String proxy) {
        String provider = UniversalCliModel.normalizeProvider(providerRaw);
        List<Map<String, String>> items = new ArrayList<>();
        String source = "preset";
        String note = "";

        if ("antigravity".equals(provider)) {
            String exe = UniversalCliModel.resolveExecutable("antigravity", cliPath);
            try {
                items.addAll(fetchAgyModels(exe, proxy));
                source = "live";
                note = items.isEmpty() ? "未返回模型列表，可手动输入模型名" : "已从本机 Antigravity CLI 实时读取 " + items.size() + " 个可用模型";
            } catch (Exception e) {
                note = "实时读取 Antigravity 模型列表失败（" + e.getMessage() + "），你仍可手动输入模型名称";
            }
        } else if ("api".equals(provider)) {
            if (apiBase != null && !apiBase.isBlank()) {
                try {
                    items.addAll(fetchOpenAiCompatibleModels(apiBase, apiKey, proxy));
                    source = "live";
                    note = items.isEmpty() ? "接口未返回模型列表，请手动填写模型名称" : "已从 API 接口读取 " + items.size() + " 个可用模型";
                } catch (Exception e) {
                    note = "该接口不支持自动拉取 /models 或暂不可达（" + e.getMessage() + "），请直接手动填写模型名称";
                }
            } else {
                note = "填写 API 地址后可尝试拉取模型列表，也可直接手动填写模型名称";
            }
        } else if ("claude".equals(provider)) {
            items.add(option("", "使用 Claude CLI 默认模型"));
            items.add(option("sonnet", "Claude Sonnet（推荐，速度与准确度均衡）"));
            items.add(option("opus", "Claude Opus（复杂岗位理解）"));
            items.add(option("haiku", "Claude Haiku（最快、最省额度）"));
            note = "也可手动输入完整模型 ID";
        } else if ("gemini".equals(provider)) {
            items.add(option("", "使用 Gemini CLI 默认模型"));
            items.add(option("gemini-2.5-flash", "Gemini 2.5 Flash（快且省额度）"));
            items.add(option("gemini-2.5-pro", "Gemini 2.5 Pro"));
            note = "也可手动输入其他 Gemini 模型名";
        } else if ("codex".equals(provider)) {
            items.add(option("gpt-5.4", "GPT-5.4"));
            items.add(option("gpt-5.4-mini", "GPT-5.4 Mini"));
            note = "也可手动输入你 Codex 账号可用的其他模型名";
        } else {
            note = "自定义 CLI 模式可留空模型名，或在参数模板中通过 {model} 引用";
        }

        return Map.of("provider", provider, "source", source, "note", note, "models", items);
    }

    static List<Map<String, String>> parseAgyModelsOutput(String stdout) {
        List<Map<String, String>> list = new ArrayList<>();
        if (stdout == null) return list;
        for (String line : stdout.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("Fetching ") || !trimmed.contains("\t")) continue;
            String[] parts = trimmed.split("\\t", 2);
            String id = parts[0].trim();
            String label = parts.length > 1 ? parts[1].trim() : id;
            if (!id.isEmpty() && id.matches("^[A-Za-z0-9_.:/@-]+$")) {
                list.add(option(id, label.equals(id) ? id : (label + " (" + id + ")")));
            }
        }
        return list;
    }

    private static List<Map<String, String>> fetchAgyModels(String executable, String proxy) throws Exception {
        if (executable == null || executable.isBlank()) throw new IllegalStateException("未找到 agy 程序");
        if ((executable.contains("/") || executable.contains("\\")) && !Files.isRegularFile(Path.of(executable))) {
            throw new IllegalStateException("未找到 " + executable);
        }
        Path tmp = Files.createTempFile("agy-models-settings-", ".json");
        Process process = null;
        try {
            Files.writeString(tmp, "{\"modelProvider\":\"\"}", StandardCharsets.UTF_8);
            ProcessBuilder pb = new ProcessBuilder(executable, "--settings", tmp.toString(), "models");
            pb.redirectErrorStream(true);
            if (proxy != null && !proxy.isBlank()) {
                pb.environment().put("HTTPS_PROXY", proxy);
                pb.environment().put("HTTP_PROXY", proxy);
                pb.environment().put("NO_PROXY", "localhost,127.0.0.1");
            }
            ProcessResult res = runProcessCapture(pb, null, 15);
            if (res.timedOut) throw new IllegalStateException("超时");
            if (res.exitCode != 0) throw new IllegalStateException("退出码 " + res.exitCode);
            return parseAgyModelsOutput(res.output);
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
        }
    }

    private record ProcessResult(int exitCode, String output, boolean timedOut) {}

    private static ProcessResult runProcessCapture(ProcessBuilder pb, byte[] stdinBytes, int timeoutSeconds) throws IOException {
        Process process = pb.start();
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (var in = process.getInputStream()) { in.transferTo(buf); } catch (Exception ignored) {}
        }, "model-cfg-proc-reader");
        reader.setDaemon(true);
        reader.start();
        try {
            if (stdinBytes != null) {
                try (var out = process.getOutputStream()) {
                    out.write(stdinBytes);
                } catch (IOException ignored) {}
            } else {
                try { process.getOutputStream().close(); } catch (IOException ignored) {}
            }
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                return new ProcessResult(-1, buf.toString(StandardCharsets.UTF_8), true);
            }
            reader.join(1000);
            return new ProcessResult(process.exitValue(), buf.toString(StandardCharsets.UTF_8), false);
        } catch (InterruptedException e) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("子进程调用已中断", e);
        }
    }

    static String modelsListEndpoint(String apiBase) {
        String endpoint = PortableModelApi.endpoint(apiBase);
        if (endpoint.endsWith("/chat/completions")) return endpoint.substring(0, endpoint.length() - "/chat/completions".length()) + "/models";
        if (endpoint.endsWith("/responses")) return endpoint.substring(0, endpoint.length() - "/responses".length()) + "/models";
        if (endpoint.endsWith("/messages")) return endpoint.substring(0, endpoint.length() - "/messages".length()) + "/models";
        throw new IllegalArgumentException("当前接口类型不支持自动查询 /models");
    }

    private static List<Map<String, String>> fetchOpenAiCompatibleModels(String apiBase, String apiKey, String proxy) throws Exception {
        String url = modelsListEndpoint(apiBase);
        URI uri = URI.create(url);
        boolean local = PortableModelApi.isLocalHost(uri.getHost());
        HttpRequest.Builder req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET();
        if (apiKey != null && !apiKey.isBlank()) {
            String normalizedBase = apiBase == null ? "" : apiBase.trim().replaceAll("/+$", "").toLowerCase(Locale.ROOT);
            if (normalizedBase.endsWith("/messages")) {
                req.header("x-api-key", apiKey).header("anthropic-version", "2023-06-01");
            } else {
                req.header("Authorization", "Bearer " + apiKey);
            }
        }
        HttpClient client = PortableModelApi.sharedClient(local, proxy);
        HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        JSONObject root = new JSONObject(resp.body());
        JSONArray data = root.optJSONArray("data");
        List<Map<String, String>> list = new ArrayList<>();
        if (data != null) {
            for (int i = 0; i < data.length() && list.size() < 100; i++) {
                JSONObject item = data.optJSONObject(i);
                if (item != null && !item.optString("id").isBlank()) {
                    String id = item.getString("id");
                    String display = item.optString("display_name", id);
                    list.add(option(id, display.equals(id) ? id : (display + " (" + id + ")")));
                }
            }
        }
        return list;
    }

    public static Map<String, String> detectLocalClis() {
        Map<String, String> found = new LinkedHashMap<>();
        for (String p : List.of("antigravity", "claude", "gemini", "codex")) {
            String candidate = UniversalCliModel.resolveExecutable(p, "");
            if ((candidate.contains("/") || candidate.contains("\\")) && Files.isRegularFile(Path.of(candidate))) {
                found.put(p, candidate);
            } else {
                String onPath = findOnPath(candidate);
                found.put(p, onPath);
            }
        }
        return found;
    }

    public static String findOnPath(String command) {
        if (command == null || command.isBlank()) return "";
        List<String> dirs = new ArrayList<>();
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) dirs.addAll(Arrays.asList(pathEnv.split(java.io.File.pathSeparator)));
        if (!isWindows()) {
            String home = System.getProperty("user.home", "");
            if (!home.isBlank()) {
                dirs.add(Path.of(home, ".local", "bin").toString());
                dirs.add(Path.of(home, ".npm-global", "bin").toString());
            }
            dirs.add("/opt/homebrew/bin");
            dirs.add("/usr/local/bin");
        }
        List<String> names = isWindows() ? List.of(command + ".exe", command + ".cmd", command) : List.of(command);
        for (String dir : dirs) {
            if (dir.isBlank()) continue;
            for (String n : names) {
                try {
                    Path p = Path.of(dir, n);
                    if (Files.isRegularFile(p)) return p.toString();
                } catch (Exception ignored) {}
            }
        }
        return "";
    }

    private static Map<String, String> option(String id, String label) {
        return Map.of("id", id, "label", label);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows");
    }

    private static boolean isMac() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("mac") || os.contains("darwin");
    }

    public static String readPersistedApiKey(Path configPath) {
        if (configPath == null) return "";
        if (isWindows()) {
            String enc = readLauncherJson(configPath).optString("encryptedApiKey", "").trim();
            return enc.isBlank() ? "" : decryptWindowsDpapi(enc);
        }
        return readPersistedUnixApiKey(configPath.getParent());
    }

    private static String scopedKeychainService(Path configDir) {
        if (configDir == null) return "com.getjobs.workbench";
        String norm = configDir.toAbsolutePath().normalize().toString();
        return "com.getjobs.workbench." + InternshipPolicy.hash(norm).substring(0, 12);
    }

    public static String readPersistedUnixApiKey(Path configDir) {
        if (isWindows()) return "";
        if (isMac()) {
            String scoped = readMacKeychainKey(scopedKeychainService(configDir));
            if (!scoped.isBlank()) return scoped;
            String legacy = readMacKeychainKey("com.getjobs.workbench");
            if (!legacy.isBlank()) return legacy;
        }
        if (configDir != null) {
            try {
                Path keyFile = configDir.resolve("api.key");
                if (Files.isRegularFile(keyFile)) return Files.readString(keyFile, StandardCharsets.UTF_8).trim();
            } catch (IOException ignored) {}
        }
        return "";
    }

    private static boolean writeMacKeychainKey(Path configDir, String secret) {
        try {
            // Pass secret via `security -i` stdin so it never appears in `ps` process argv.
            String service = scopedKeychainService(configDir);
            String escaped = secret.replace("\\", "\\\\").replace("\"", "\\\"");
            String cmd = "add-generic-password -U -s \"" + service + "\" -a \"api_key\" -w \"" + escaped + "\"\n";
            ProcessBuilder pb = new ProcessBuilder("security", "-i").redirectErrorStream(true);
            ProcessResult res = runProcessCapture(pb, cmd.getBytes(StandardCharsets.UTF_8), 8);
            return !res.timedOut && res.exitCode == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String readMacKeychainKey(String service) {
        try {
            ProcessBuilder pb = new ProcessBuilder("security", "find-generic-password",
                    "-s", service, "-a", "api_key", "-w")
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            ProcessResult res = runProcessCapture(pb, null, 5);
            if (!res.timedOut && res.exitCode == 0) return res.output.trim();
        } catch (Exception ignored) {}
        return "";
    }

    private static void deleteMacKeychainKey(Path configDir) {
        for (String svc : List.of(scopedKeychainService(configDir), "com.getjobs.workbench")) {
            try {
                ProcessBuilder pb = new ProcessBuilder("security", "delete-generic-password",
                        "-s", svc, "-a", "api_key")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD);
                runProcessCapture(pb, null, 5);
            } catch (Exception ignored) {}
        }
    }

    /** Encrypt API key via Windows DPAPI (current user scope), passing secret only over stdin, never argv. */
    static String encryptWindowsDpapi(String plainSecret) throws IOException {
        String windir = System.getenv("WINDIR");
        String ps = windir != null ? Path.of(windir, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString() : "powershell.exe";
        ProcessBuilder pb = new ProcessBuilder(ps, "-NoProfile", "-NonInteractive", "-Command",
                "$raw=[Console]::In.ReadToEnd(); $sec=ConvertTo-SecureString $raw -AsPlainText -Force; [Console]::Out.Write((ConvertFrom-SecureString $sec))")
                .redirectErrorStream(true);
        ProcessResult res = runProcessCapture(pb, plainSecret.getBytes(StandardCharsets.UTF_8), 10);
        String encrypted = res.output.trim();
        if (res.timedOut || res.exitCode != 0 || encrypted.isBlank()) {
            throw new IOException("Windows DPAPI 加密失败");
        }
        return encrypted;
    }

    /** Decrypt Windows DPAPI-protected API key over stdin, returning empty string if unreadable. */
    static String decryptWindowsDpapi(String encryptedSecret) {
        if (encryptedSecret == null || encryptedSecret.isBlank()) return "";
        try {
            String windir = System.getenv("WINDIR");
            String ps = windir != null ? Path.of(windir, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString() : "powershell.exe";
            ProcessBuilder pb = new ProcessBuilder(ps, "-NoProfile", "-NonInteractive", "-Command",
                    "$enc=[Console]::In.ReadToEnd().Trim(); $sec=ConvertTo-SecureString $enc; $cred=New-Object Net.NetworkCredential('',$sec); [Console]::Out.Write($cred.Password)")
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            ProcessResult res = runProcessCapture(pb, encryptedSecret.getBytes(StandardCharsets.UTF_8), 10);
            return (!res.timedOut && res.exitCode == 0) ? res.output : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static void writeUnixKeyFile(Path configDir, String plainSecret) throws IOException {
        Files.createDirectories(configDir);
        Path keyFile = configDir.resolve("api.key");
        Files.writeString(keyFile, plainSecret, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(keyFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {}
    }

    private static void deleteUnixKeyFile(Path configDir) {
        try { Files.deleteIfExists(configDir.resolve("api.key")); } catch (IOException ignored) {}
    }
}
