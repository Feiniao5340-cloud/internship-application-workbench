package com.getjobs.worker.boss;

import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Text-only local CLI bridge for subscription-based AI tools without an API key
 * (Antigravity CLI, Claude Code CLI, Gemini CLI, Codex CLI, or any user-specified command template).
 */
final class UniversalCliModel {
    private static final String SAFETY_PREAMBLE =
            "只根据提供的文本分类。禁止使用工具、读取文件、访问网络或执行任何操作。仅输出一个合法的 JSON 对象，不要输出额外解释。\n";

    static boolean isCliProvider(String provider) {
        if (provider == null) return false;
        return switch (provider.trim().toLowerCase(Locale.ROOT)) {
            case "antigravity", "agy", "claude", "gemini", "codex", "custom-cli", "cli" -> true;
            default -> false;
        };
    }

    static String normalizeProvider(String provider) {
        if (provider == null || provider.isBlank()) return "api";
        return switch (provider.trim().toLowerCase(Locale.ROOT)) {
            case "agy", "antigravity" -> "antigravity";
            case "claude", "claude-code" -> "claude";
            case "gemini", "gemini-cli" -> "gemini";
            case "codex" -> "codex";
            case "cli", "custom-cli" -> "custom-cli";
            case "api", "openai", "openai-compatible", "anthropic", "ollama" -> "api";
            default -> provider.trim().toLowerCase(Locale.ROOT);
        };
    }

    static List<String> tokenizeArgs(String template) {
        List<String> tokens = new ArrayList<>();
        if (template == null || template.isBlank()) return tokens;
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < template.length(); i++) {
            char ch = template.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else if (ch == '\\' && quote == '"' && i + 1 < template.length() && template.charAt(i + 1) == '"') {
                    current.append('"');
                    i++;
                } else {
                    current.append(ch);
                }
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (Character.isWhitespace(ch)) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(ch);
            }
        }
        if (quote != 0) throw new IllegalArgumentException("自定义CLI参数引号未闭合，请检查配置");
        if (!current.isEmpty()) tokens.add(current.toString());
        return tokens;
    }

    static List<String> buildCommand(String provider, String executable, String model, String customArgs,
                                     Path runDir, Path promptFile, Path schemaFile, Path outputFile, boolean fastMode) {
        return buildCommand(provider, executable, model, customArgs, runDir, promptFile, schemaFile, outputFile,
                runDir.resolve("agy-settings.json"), fastMode);
    }

    static List<String> buildCommand(String provider, String executable, String model, String customArgs,
                                     Path runDir, Path promptFile, Path schemaFile, Path outputFile,
                                     Path agySettingsFile, boolean fastMode) {
        String normalized = normalizeProvider(provider);
        List<String> cmd = new ArrayList<>();
        cmd.add(executable);

        if (customArgs != null && !customArgs.isBlank()) {
            for (String token : tokenizeArgs(customArgs)) {
                cmd.add(token
                        .replace("{prompt_file}", promptFile.toString())
                        .replace("{schema_file}", schemaFile.toString())
                        .replace("{output_file}", outputFile.toString())
                        .replace("{model}", model == null ? "" : model));
            }
            return cmd;
        }

        switch (normalized) {
            case "codex" -> {
                cmd.addAll(List.of("exec", "--ignore-user-config", "--ephemeral",
                        "--model", (model == null || model.isBlank()) ? "gpt-5.4" : model,
                        "--skip-git-repo-check", "--sandbox", "read-only", "--color", "never",
                        "-c", "features.shell_tool=false", "-c", "features.apps=false", "-c", "features.multi_agent=false",
                        "-c", "web_search=\"disabled\"", "-c", "model_reasoning_effort=\"medium\"",
                        "-C", runDir.toString(), "--output-schema", schemaFile.toString(),
                        "-o", outputFile.toString(), "-"));
                if (fastMode) {
                    cmd.addAll(cmd.size() - 1, List.of("-c", "service_tier=\"priority\"", "-c", "features.fast_mode=true"));
                }
            }
            case "claude" -> {
                cmd.addAll(List.of("-p", "--output-format", "text", "--no-session-persistence", "--tools", ""));
                if (model != null && !model.isBlank()) cmd.addAll(List.of("--model", model));
            }
            case "gemini" -> {
                cmd.addAll(List.of("-p", ""));
                if (model != null && !model.isBlank()) cmd.addAll(List.of("-m", model));
            }
            case "antigravity" -> {
                cmd.addAll(List.of(
                        "--settings", agySettingsFile.toString(),
                        "--disable-slash-commands",
                        "--input-format", "stream-json",
                        "--output-format", "stream-json",
                        "--json-schema", schemaFile.toString()));
                if (model != null && !model.isBlank()) cmd.addAll(List.of("--model", model));
            }
            case "custom-cli" -> {
                // No extra args: executable reads prompt from stdin and prints JSON to stdout.
            }
            default -> throw new IllegalArgumentException("不支持的本地CLI模型来源：" + provider);
        }
        return cmd;
    }

    static boolean usesAgyStreamJson(String provider, String customArgs) {
        return (customArgs == null || customArgs.isBlank()) && "antigravity".equals(normalizeProvider(provider));
    }

    static String encodeAgyUserEvent(String prompt) {
        return new JSONObject()
                .put("event", "user")
                .put("message", new JSONObject().put("content", prompt))
                .toString() + "\n";
    }

    static String parseOutput(String provider, String customArgs, String rawOutput) {
        if (usesAgyStreamJson(provider, customArgs)) {
            JSONObject lastResult = null;
            for (String line : rawOutput.split("\\R")) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("{")) continue;
                try {
                    JSONObject obj = new JSONObject(trimmed);
                    if ("result".equals(obj.optString("event")) && obj.has("result")) {
                        lastResult = obj.getJSONObject("result");
                    } else if (obj.has("structured_output") || obj.has("response")) {
                        lastResult = obj;
                    }
                } catch (Exception ignored) {
                    // Ignore non-JSON diagnostic lines if any.
                }
            }
            if (lastResult != null) {
                String status = lastResult.optString("status", "SUCCESS");
                if (!"SUCCESS".equalsIgnoreCase(status)) {
                    String err = lastResult.optString("error", "");
                    throw new InternshipModel.ModelFailure(err.isBlank() ? "Antigravity CLI 执行未成功（" + status + "）" : InternshipModel.processFailure(err, 1));
                }
                if (lastResult.has("structured_output") && !lastResult.isNull("structured_output")) {
                    Object structured = lastResult.get("structured_output");
                    if (structured instanceof JSONObject obj) return obj.toString();
                    return PortableModelApi.extractJson(String.valueOf(structured));
                }
                if (lastResult.has("response") && !lastResult.isNull("response")) {
                    return PortableModelApi.extractJson(lastResult.getString("response"));
                }
            }
        }
        return PortableModelApi.extractJson(rawOutput);
    }

    static boolean usesOutputFile(String provider, String customArgs) {
        if (customArgs != null && !customArgs.isBlank()) return customArgs.contains("{output_file}");
        return "codex".equals(normalizeProvider(provider));
    }

    static boolean usesPromptFile(String customArgs) {
        return customArgs != null && customArgs.contains("{prompt_file}");
    }

    static String resolveExecutable(String provider, String configured) {
        if (configured != null && !configured.isBlank()) {
            String trimmed = configured.trim();
            if (!trimmed.contains("/") && !trimmed.contains("\\")) {
                String resolved = ModelRuntimeConfig.findOnPath(trimmed);
                if (!resolved.isBlank()) return resolved;
            }
            return trimmed;
        }
        String normalized = normalizeProvider(provider);
        if ("antigravity".equals(normalized)) {
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                Path winAgy = Path.of(localAppData, "agy", "bin", "agy.exe");
                if (Files.isRegularFile(winAgy)) return winAgy.toString();
            }
            String home = System.getProperty("user.home", "");
            if (!home.isBlank()) {
                Path unixAgy = Path.of(home, ".local", "bin", "agy");
                if (Files.isRegularFile(unixAgy)) return unixAgy.toString();
            }
            String onPath = ModelRuntimeConfig.findOnPath("agy");
            return onPath.isBlank() ? "agy" : onPath;
        }
        String baseCmd = switch (normalized) {
            case "claude" -> "claude";
            case "gemini" -> "gemini";
            case "codex" -> "codex";
            default -> "";
        };
        if (baseCmd.isBlank()) return "";
        String onPath = ModelRuntimeConfig.findOnPath(baseCmd);
        return onPath.isBlank() ? baseCmd : onPath;
    }

    static String run(String provider, String configuredExecutable, String model, String customArgs,
                      boolean fastMode, String proxy, int timeoutSeconds, String prompt, BooleanSupplier stopped) throws Exception {
        String normalized = normalizeProvider(provider);
        String executable = resolveExecutable(normalized, configuredExecutable);
        if (executable.isBlank()) {
            throw new IllegalStateException("请先在“配置模型”中填写本地CLI程序路径");
        }
        if ((executable.contains("/") || executable.contains("\\")) && !Files.isRegularFile(Path.of(executable))) {
            throw new IllegalStateException("未找到本地模型程序：" + executable + "，请检查安装和启动配置");
        }

        Path root = Path.of("data", "internship", "model-runs").toAbsolutePath();
        Files.createDirectories(root);
        Path run = Files.createTempDirectory(root, "run-");
        Path promptFile = run.resolve("prompt.txt");
        Path schemaFile = run.resolve("schema.json");
        Path agySettingsFile = run.resolve("agy-settings.json");
        Path outputFile = run.resolve("answer.json");
        Path stdoutFile = run.resolve("stdout.txt");
        Path errorsFile = run.resolve("stderr-private.txt");
        Process process = null;
        try {
            String fullPrompt = SAFETY_PREAMBLE + prompt;
            Files.writeString(promptFile, fullPrompt, StandardCharsets.UTF_8);
            Files.writeString(schemaFile, InternshipModel.schema().toString(), StandardCharsets.UTF_8);
            if (usesAgyStreamJson(normalized, customArgs)) {
                Files.writeString(agySettingsFile, "{\"modelProvider\":\"\"}", StandardCharsets.UTF_8);
            }

            List<String> command = buildCommand(normalized, executable, model, customArgs, run, promptFile, schemaFile, outputFile, agySettingsFile, fastMode);
            boolean readFromOutputFile = usesOutputFile(normalized, customArgs);
            boolean passPromptViaFile = usesPromptFile(customArgs);
            boolean agyStream = usesAgyStreamJson(normalized, customArgs);

            ProcessBuilder builder = new ProcessBuilder(command).directory(run.toFile())
                    .redirectError(errorsFile.toFile());
            if (readFromOutputFile) {
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            } else {
                builder.redirectOutput(stdoutFile.toFile());
            }
            if (proxy != null && !proxy.isBlank()) {
                builder.environment().put("HTTPS_PROXY", proxy);
                builder.environment().put("HTTP_PROXY", proxy);
                builder.environment().put("NO_PROXY", "localhost,127.0.0.1");
            }

            process = builder.start();
            try (var input = process.getOutputStream()) {
                if (agyStream) {
                    input.write(encodeAgyUserEvent(fullPrompt).getBytes(StandardCharsets.UTF_8));
                } else if (!passPromptViaFile) {
                    input.write(fullPrompt.getBytes(StandardCharsets.UTF_8));
                }
            } catch (java.io.IOException ignoredBrokenPipe) {
                // Process may have exited immediately (e.g. auth/flag error); let exitCode + errorsFile surface the real cause.
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.min(Math.max(timeoutSeconds, 15), 300));
            while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                if (stopped.getAsBoolean()) throw new InterruptedException("模型已暂停");
                if (System.nanoTime() > deadline) throw new java.util.concurrent.TimeoutException("模型响应超时");
            }
            if (stopped.getAsBoolean()) throw new InterruptedException("模型已暂停");
            Path resultFile = readFromOutputFile ? outputFile : stdoutFile;
            if (process.exitValue() != 0 || !Files.isRegularFile(resultFile)) {
                throw new InternshipModel.ModelFailure(InternshipModel.processFailure(InternshipModel.readErrorTail(errorsFile), process.exitValue()));
            }
            if (Files.size(resultFile) > 500_000) throw new IllegalStateException("模型结果过大");
            String text = Files.readString(resultFile, StandardCharsets.UTF_8).trim();
            return parseOutput(normalized, customArgs, text);
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            InternshipModel.cleanupRun(run, promptFile, schemaFile, agySettingsFile, outputFile, stdoutFile, errorsFile);
        }
    }
}
