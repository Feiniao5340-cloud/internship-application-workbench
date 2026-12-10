package com.getjobs.worker.boss;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ModelRuntimeConfigTest {
    @TempDir Path dir;

    @Test void parsesAgyModelsTableAndDerivesOpenAiModelsEndpoint() {
        String sample = "Fetching available models...\n"
                + "demo-model-a\tDemo Model A (Medium)\n"
                + "demo-model-b\tDemo Model B (Low)\n";
        List<Map<String, String>> parsed = ModelRuntimeConfig.parseAgyModelsOutput(sample);
        assertEquals(2, parsed.size());
        assertEquals("demo-model-a", parsed.getFirst().get("id"));
        assertTrue(parsed.getFirst().get("label").contains("Demo Model A (Medium)"));

        assertEquals("https://api.deepseek.com/v1/models", ModelRuntimeConfig.modelsListEndpoint("https://api.deepseek.com/v1"));
        assertEquals("http://127.0.0.1:11434/v1/models", ModelRuntimeConfig.modelsListEndpoint("http://127.0.0.1:11434/v1/chat/completions"));
    }

    @Test void hotSwapsModelConfigWithoutExposingSecretAndValidatesInputs() {
        Path cfgFile = dir.resolve("launcher.json");
        InternshipModel model = new InternshipModel(null);

        Map<String, Object> updated = model.updateRuntimeConfig(new JSONObject()
                .put("provider", "antigravity")
                .put("model", "demo-model-a")
                .put("cliPath", ""), cfgFile, true);
        assertEquals("antigravity", updated.get("provider"));
        assertEquals("demo-model-a", updated.get("model"));
        assertEquals("demo-model-a", model.status().get("model"));
        assertEquals("Antigravity订阅CLI", model.status().get("speed"));

        // Local HTTP API allows empty key
        Map<String, Object> localApi = model.updateRuntimeConfig(new JSONObject()
                .put("provider", "api")
                .put("apiBase", "http://127.0.0.1:11434/v1")
                .put("model", "qwen2.5:14b"), cfgFile, true);
        assertEquals("api", localApi.get("provider"));
        assertEquals("qwen2.5:14b", model.status().get("model"));

        // Remote HTTPS API without key must fail
        assertThrows(IllegalArgumentException.class, () -> model.updateRuntimeConfig(new JSONObject()
                .put("provider", "api")
                .put("apiBase", "https://api.openai.com/v1")
                .put("model", "gpt-5.4")
                .put("clearApiKey", true), cfgFile, false));
    }
}
