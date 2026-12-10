package com.getjobs.worker.boss;

import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class UniversalCliModelTest {
    @Test void normalizesProvidersAndBuildsPresetCommands() {
        assertEquals("antigravity", UniversalCliModel.normalizeProvider("agy"));
        assertEquals("claude", UniversalCliModel.normalizeProvider("claude-code"));
        assertEquals("gemini", UniversalCliModel.normalizeProvider("gemini-cli"));
        assertEquals("custom-cli", UniversalCliModel.normalizeProvider("cli"));
        assertEquals("api", UniversalCliModel.normalizeProvider("openai-compatible"));

        Path run = Path.of("tmp-run"), prompt = run.resolve("prompt.txt"), schema = run.resolve("schema.json"), out = run.resolve("answer.json");
        List<String> agyCmd = UniversalCliModel.buildCommand("antigravity", "agy", "demo-model-low", "", run, prompt, schema, out, false);
        assertTrue(agyCmd.contains("--disable-slash-commands"));
        assertTrue(agyCmd.contains("--input-format"));
        assertTrue(agyCmd.contains("stream-json"));
        assertTrue(agyCmd.contains("--json-schema"));
        assertTrue(agyCmd.contains("--model"));
        assertTrue(agyCmd.contains("demo-model-low"));

        List<String> claudeCmd = UniversalCliModel.buildCommand("claude", "claude", "sonnet", "", run, prompt, schema, out, false);
        assertTrue(claudeCmd.contains("--no-session-persistence"));
        assertTrue(claudeCmd.contains("--model"));
        assertTrue(claudeCmd.contains("sonnet"));

        List<String> geminiCmd = UniversalCliModel.buildCommand("gemini", "gemini", "gemini-2.5-flash", "", run, prompt, schema, out, false);
        assertEquals(List.of("gemini", "-p", "", "-m", "gemini-2.5-flash"), geminiCmd);
    }

    @Test void parsesAgyStreamJsonStructuredOutputAndEncodesUserEvent() {
        String encoded = UniversalCliModel.encodeAgyUserEvent("hello\n\"world\"");
        assertTrue(encoded.endsWith("\n"));
        assertTrue(encoded.contains("\"event\":\"user\""));

        String ndjson = "{\"event\":\"init\"}\n"
                + "{\"event\":\"step_update\",\"step_update\":{\"state\":\"DONE\"}}\n"
                + "{\"event\":\"result\",\"result\":{\"status\":\"SUCCESS\",\"structured_output\":{\"decision\":\"apply\",\"reason\":\"ok\"}}}\n";
        String parsed = UniversalCliModel.parseOutput("antigravity", "", ndjson);
        assertEquals("apply", new org.json.JSONObject(parsed).getString("decision"));
    }

    @Test void expandsCustomCliArgumentTemplateWithQuotesAndPlaceholders() {
        Path run = Path.of("tmp-run"), prompt = run.resolve("prompt.txt"), schema = run.resolve("schema.json"), out = run.resolve("answer.json");
        List<String> cmd = UniversalCliModel.buildCommand("custom-cli", "my-agent", "my-model",
                "run --model {model} --prompt-file \"{prompt_file}\" --out {output_file}",
                run, prompt, schema, out, false);
        assertEquals(List.of("my-agent", "run", "--model", "my-model", "--prompt-file", prompt.toString(), "--out", out.toString()), cmd);
        assertTrue(UniversalCliModel.usesPromptFile("--prompt-file {prompt_file}"));
        assertTrue(UniversalCliModel.usesOutputFile("custom-cli", "--out {output_file}"));
        assertThrows(IllegalArgumentException.class, () -> UniversalCliModel.tokenizeArgs("--flag \"unclosed"));
    }
}
