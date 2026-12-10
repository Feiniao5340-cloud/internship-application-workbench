package com.getjobs.worker.boss;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortableModelApiTest {
    @Test void supportsOpenAiAnthropicGeminiAndLocalApiSurfaces() {
        assertEquals("https://example.test/v1/chat/completions", PortableModelApi.endpoint("https://example.test/v1/"));
        assertEquals("https://example.test/v1/responses", PortableModelApi.endpoint("https://example.test/v1/responses"));
        assertEquals("https://api.anthropic.com/v1/messages", PortableModelApi.endpoint("https://api.anthropic.com/v1/messages"));
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent",
                PortableModelApi.endpoint("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"));
        assertEquals("http://127.0.0.1:11434/v1/chat/completions", PortableModelApi.endpoint("http://127.0.0.1:11434/v1"));
    }

    @Test void disallowsPlainRemoteHttpAndEmbeddedCredentials() {
        for (String base : new String[]{"http://example.test/v1", "https://secret@example.test/v1", "https://example.test/v1?key=secret"}) {
            assertThrows(IllegalArgumentException.class, () -> PortableModelApi.endpoint(base));
        }
    }

    @Test void parsesAllSupportedResponseFormatsAndExtractsFencedJson() {
        assertEquals("{}", PortableModelApi.parse("{\"choices\":[{\"message\":{\"content\":\"{}\"}}]}"));
        assertEquals("{}", PortableModelApi.parse("{\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":\"{}\"}]}]}"));
        assertEquals("{}", PortableModelApi.parse("{\"content\":[{\"type\":\"text\",\"text\":\"{}\"}]}"));
        assertEquals("{}", PortableModelApi.parse("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"{}\"}]}}]}"));
        assertThrows(IllegalStateException.class, () -> PortableModelApi.parse("{}"));

        assertEquals("{\"decision\":\"apply\"}", PortableModelApi.extractJson("```json\n{\"decision\":\"apply\"}\n```"));
        assertEquals("{\"decision\":\"skip\"}", PortableModelApi.extractJson("分析结果如下：\n{\"decision\":\"skip\"}\n以上"));
    }
}
