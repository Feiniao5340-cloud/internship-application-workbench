package com.getjobs.worker.boss;

import org.json.*;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Optional per-user API configuration supporting OpenAI-compatible, Responses, Anthropic, Gemini and local endpoints. */
final class PortableModelApi {
    enum Protocol { OPENAI_CHAT, OPENAI_RESPONSES, ANTHROPIC_MESSAGES, GEMINI_GENERATE }
    private static final ConcurrentHashMap<String, HttpClient> CLIENTS = new ConcurrentHashMap<>();

    static boolean isLocalHost(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host);
    }

    static ProxySelector parseHttpProxy(String rawProxy) {
        if (rawProxy == null || rawProxy.isBlank()) return null;
        String candidate = rawProxy.trim();
        if (candidate.contains("=")) {
            String httpsPart = "", httpPart = "";
            for (String segment : candidate.split(";")) {
                String s = segment.trim();
                int eq = s.indexOf('=');
                if (eq <= 0) continue;
                String k = s.substring(0, eq).trim().toLowerCase(java.util.Locale.ROOT);
                String v = s.substring(eq + 1).trim();
                if ("https".equals(k)) httpsPart = v;
                else if ("http".equals(k)) httpPart = v;
            }
            candidate = !httpsPart.isBlank() ? httpsPart : httpPart;
            if (candidate.isBlank()) return null;
        }
        String lower = candidate.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("socks")) return null;
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            candidate = "http://" + candidate;
        }
        try {
            URI proxyUri = URI.create(candidate);
            if (proxyUri.getHost() != null && proxyUri.getPort() > 0) {
                return ProxySelector.of(new InetSocketAddress(proxyUri.getHost(), proxyUri.getPort()));
            }
        } catch (IllegalArgumentException ignored) {}
        return null;
    }

    static HttpClient sharedClient(boolean local, String proxy) {
        String key = (local || proxy == null || proxy.isBlank()) ? "__direct__" : proxy.trim();
        return CLIENTS.computeIfAbsent(key, k -> {
            HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20));
            if (!"__direct__".equals(k)) {
                ProxySelector selector = parseHttpProxy(k);
                if (selector != null) b.proxy(selector);
            }
            return b.build();
        });
    }

    static Protocol detectProtocol(String endpoint) {
        String lower = endpoint.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains(":generatecontent")) return Protocol.GEMINI_GENERATE;
        if (lower.endsWith("/messages")) return Protocol.ANTHROPIC_MESSAGES;
        if (lower.endsWith("/responses")) return Protocol.OPENAI_RESPONSES;
        return Protocol.OPENAI_CHAT;
    }

    static String endpoint(String base) {
        if (base == null || base.isBlank()) throw new IllegalArgumentException("请先填写模型API地址");
        URI uri = URI.create(base.trim());
        String host = uri.getHost();
        if (host == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getScheme().equals("https") || (uri.getScheme().equals("http") && isLocalHost(host)))) {
            throw new IllegalArgumentException("模型地址须为HTTPS，或本机HTTP地址");
        }
        String value = base.trim().replaceAll("/+$", "");
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith("/chat/completions") || lower.endsWith("/responses")
                || lower.endsWith("/messages") || lower.contains(":generatecontent")) {
            return value;
        }
        return value + "/chat/completions";
    }

    static String send(String base, String key, String model, String prompt, int timeout) {
        return send(base, key, model, prompt, timeout, "", () -> false);
    }

    static String send(String base, String key, String model, String prompt, int timeout, String proxy) {
        return send(base, key, model, prompt, timeout, proxy, () -> false);
    }

    static String send(String base, String key, String model, String prompt, int timeout, String proxy, BooleanSupplier stopped) {
        String endpoint = endpoint(base);
        URI uri = URI.create(endpoint);
        boolean local = isLocalHost(uri.getHost());
        Protocol protocol = detectProtocol(endpoint);
        if (protocol != Protocol.GEMINI_GENERATE && (model == null || model.isBlank())) {
            throw new IllegalStateException("请先配置自己的模型名称");
        }
        if (!local && (key == null || key.isBlank())) {
            throw new IllegalStateException("请先配置自己的API密钥");
        }
        CompletableFuture<HttpResponse<String>> future = null;
        try {
            JSONObject body = buildBody(protocol, model, prompt);
            int clampedTimeout = Math.max(10, timeout);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(clampedTimeout))
                    .header("Content-Type", "application/json");
            if (key != null && !key.isBlank()) {
                switch (protocol) {
                    case ANTHROPIC_MESSAGES -> req.header("x-api-key", key).header("anthropic-version", "2023-06-01");
                    case GEMINI_GENERATE -> req.header("x-goog-api-key", key);
                    default -> req.header("Authorization", "Bearer " + key);
                }
            } else if (protocol == Protocol.ANTHROPIC_MESSAGES) {
                req.header("anthropic-version", "2023-06-01");
            }
            HttpRequest request = req.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            HttpClient client = sharedClient(local, proxy);
            future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(clampedTimeout + 5L);
            HttpResponse<String> response = null;
            while (response == null) {
                if (stopped != null && stopped.getAsBoolean()) {
                    future.cancel(true);
                    throw new IllegalStateException("模型任务已暂停");
                }
                if (System.nanoTime() > deadline) {
                    future.cancel(true);
                    throw new IllegalStateException("模型响应超时，请检查网络或代理");
                }
                try {
                    response = future.get(250, TimeUnit.MILLISECONDS);
                } catch (TimeoutException waiting) {
                    // Continue cooperative poll against stopped flag.
                }
            }
            if (response.statusCode() != 200) {
                throw new IllegalStateException("模型服务返回HTTP " + response.statusCode() + "，请检查地址、授权及额度");
            }
            return extractJson(parse(response.body()));
        } catch (InterruptedException e) {
            if (future != null) future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型请求已中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof java.io.IOException) {
                throw new IllegalStateException("模型服务连接失败，请检查网络", cause);
            }
            if (cause instanceof RuntimeException re) throw re;
            throw new IllegalStateException("模型服务连接失败，请检查网络", cause);
        }
    }

    static JSONObject buildBody(Protocol protocol, String model, String prompt) {
        return switch (protocol) {
            case OPENAI_RESPONSES -> new JSONObject().put("model", model).put("input", prompt);
            case ANTHROPIC_MESSAGES -> new JSONObject().put("model", model).put("max_tokens", 2048)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt)));
            case GEMINI_GENERATE -> new JSONObject()
                    .put("contents", new JSONArray().put(new JSONObject().put("role", "user")
                            .put("parts", new JSONArray().put(new JSONObject().put("text", prompt)))))
                    .put("generationConfig", new JSONObject().put("responseMimeType", "application/json"));
            case OPENAI_CHAT -> new JSONObject().put("model", model)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt)));
        };
    }

    static String parse(String text) {
        JSONObject response = new JSONObject(text);
        if (response.has("choices")) {
            Object content = response.getJSONArray("choices").getJSONObject(0).getJSONObject("message").get("content");
            if (content instanceof String s) return s;
            if (content instanceof JSONArray arr) {
                StringBuilder sb = new StringBuilder();
                for (Object part : arr) {
                    if (part instanceof JSONObject obj && obj.has("text")) sb.append(obj.getString("text"));
                }
                if (!sb.isEmpty()) return sb.toString();
            }
        }
        if (response.has("output")) {
            StringBuilder result = new StringBuilder();
            for (Object raw : response.optJSONArray("output", new JSONArray())) {
                JSONObject item = (JSONObject) raw;
                for (Object part : item.optJSONArray("content", new JSONArray())) {
                    JSONObject content = (JSONObject) part;
                    if ("output_text".equals(content.optString("type")) || "text".equals(content.optString("type"))) {
                        result.append(content.optString("text"));
                    }
                }
            }
            if (!result.isEmpty()) return result.toString();
        }
        if (response.has("content") && response.get("content") instanceof JSONArray arr) {
            StringBuilder result = new StringBuilder();
            for (Object raw : arr) {
                if (raw instanceof JSONObject item && "text".equals(item.optString("type"))) {
                    result.append(item.optString("text"));
                }
            }
            if (!result.isEmpty()) return result.toString();
        }
        if (response.has("candidates")) {
            StringBuilder result = new StringBuilder();
            JSONArray candidates = response.getJSONArray("candidates");
            if (!candidates.isEmpty()) {
                JSONObject content = candidates.getJSONObject(0).optJSONObject("content");
                if (content != null) {
                    for (Object raw : content.optJSONArray("parts", new JSONArray())) {
                        if (raw instanceof JSONObject part && part.has("text")) result.append(part.getString("text"));
                    }
                }
            }
            if (!result.isEmpty()) return result.toString();
        }
        throw new IllegalStateException("模型没有返回可用文本，请检查接口类型");
    }

    /** Extract the first valid JSON object from plain JSON, fenced markdown blocks, or wrapped model prose. */
    static String extractJson(String raw) {
        if (raw == null) throw new IllegalStateException("模型没有返回可用文本");
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) throw new IllegalStateException("模型没有返回可用文本");
        if (isValidJsonObject(trimmed)) return trimmed;
        int fenceStart = trimmed.indexOf("```");
        while (fenceStart >= 0) {
            int lineEnd = trimmed.indexOf('\n', fenceStart + 3);
            int fenceEnd = lineEnd > 0 ? trimmed.indexOf("```", lineEnd) : -1;
            if (lineEnd > 0 && fenceEnd > lineEnd) {
                String candidate = trimmed.substring(lineEnd + 1, fenceEnd).trim();
                if (isValidJsonObject(candidate)) return candidate;
            }
            fenceStart = fenceEnd > 0 ? trimmed.indexOf("```", fenceEnd + 3) : -1;
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            String candidate = trimmed.substring(start, end + 1).trim();
            if (isValidJsonObject(candidate)) return candidate;
        }
        return trimmed;
    }

    private static boolean isValidJsonObject(String text) {
        if (!text.startsWith("{") || !text.endsWith("}")) return false;
        try {
            new JSONObject(text);
            return true;
        } catch (JSONException ignored) {
            return false;
        }
    }
}
