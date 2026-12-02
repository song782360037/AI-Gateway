package com.code.aigateway.api.request;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 入站 DTO 对未建模字段的透传验证。
 * <p>
 * DTO 只声明统计/校验必需的字段，其余字段必须经 additionalProperties 原样到达协议适配器，
 * 否则 SDK 解析器中对应的分支在真实 HTTP 链路上不可达。
 * </p>
 */
class ExtensibleRequestTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private Map<String, Object> roundTrip(Object dto) {
        return mapper.convertValue(dto, new TypeReference<Map<String, Object>>() {});
    }

    @Test
    void openAiChatKeepsSamplingToolAndVendorFields() throws Exception {
        OpenAiChatCompletionRequest dto = mapper.readValue("""
                {"model":"gpt-x","messages":[{"role":"user","content":"hi","name":"alice"}],
                 "n":2,"seed":7,"logprobs":true,"top_logprobs":3,"frequency_penalty":0.5,"presence_penalty":0.1,
                 "user":"u1","store":false,"prompt_cache_key":"pk","service_tier":"flex",
                 "enable_thinking":true,"thinking":{"type":"enabled"},"reasoning":{"effort":"low"},
                 "response_format":{"type":"json_schema","json_schema":{"name":"s","strict":true,
                   "schema":{"type":"object"},"vendor_extra":1}}}
                """, OpenAiChatCompletionRequest.class);

        Map<String, Object> body = roundTrip(dto);

        assertEquals(2, body.get("n"));
        assertEquals(7, body.get("seed"));
        assertEquals(true, body.get("logprobs"));
        assertEquals(3, body.get("top_logprobs"));
        assertEquals(0.5, ((Number) body.get("frequency_penalty")).doubleValue());
        assertEquals("u1", body.get("user"));
        assertFalse((Boolean) body.get("store"));
        assertEquals("pk", body.get("prompt_cache_key"));
        assertEquals("flex", body.get("service_tier"));
        assertEquals(true, body.get("enable_thinking"));
        assertEquals("enabled", ((Map<?, ?>) body.get("thinking")).get("type"));
        assertEquals("low", ((Map<?, ?>) body.get("reasoning")).get("effort"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        assertEquals("alice", messages.getFirst().get("name"));

        @SuppressWarnings("unchecked")
        Map<String, Object> jsonSchema = (Map<String, Object>) ((Map<?, ?>) body.get("response_format")).get("json_schema");
        assertEquals(true, jsonSchema.get("strict"));
        assertEquals(1, jsonSchema.get("vendor_extra"));
        // 已声明的字段仍然正常映射
        assertEquals("gpt-x", body.get("model"));
    }

    @Test
    void anthropicKeepsThinkingOptionsAndServerFeatures() throws Exception {
        AnthropicMessagesRequest dto = mapper.readValue("""
                {"model":"claude-x","max_tokens":100,
                 "messages":[{"role":"user","content":[{"type":"text","text":"hi","cache_control":{"type":"ephemeral"}}]},
                             {"role":"user","content":[{"type":"document","custom":true}]}],
                 "thinking":{"type":"adaptive","summary":"detailed","display":"summarized"},
                 "output_config":{"effort":"high"},
                 "mcp_servers":[{"label":"ctx","type":"url","url":"https://mcp.example"}],
                 "context_management":{"edits":[{"type":"clear_tool_uses_20250919"}]},
                 "service_tier":"standard","metadata":{"user_id":"u9"}}
                """, AnthropicMessagesRequest.class);

        Map<String, Object> body = roundTrip(dto);

        @SuppressWarnings("unchecked")
        Map<String, Object> thinking = (Map<String, Object>) body.get("thinking");
        assertEquals("adaptive", thinking.get("type"));
        assertEquals("detailed", thinking.get("summary"));
        assertEquals("summarized", thinking.get("display"));
        assertEquals("high", ((Map<?, ?>) body.get("output_config")).get("effort"));
        assertEquals(1, ((List<?>) body.get("mcp_servers")).size());
        assertTrue(body.containsKey("context_management"));
        assertEquals("standard", body.get("service_tier"));
        assertEquals("u9", ((Map<?, ?>) body.get("metadata")).get("user_id"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> second = (List<Map<String, Object>>) messages.get(1).get("content");
        assertEquals(true, second.getFirst().get("custom"));
    }

    @Test
    void responsesKeepsTextFormatAndSessionFields() throws Exception {
        OpenAiResponsesRequest dto = mapper.readValue("""
                {"model":"gpt-x","input":"hi",
                 "text":{"format":{"type":"json_schema","name":"s","strict":true,"schema":{"type":"object"}},
                         "verbosity":"low"},
                 "include":["reasoning.encrypted_content"],"truncation":"auto","store":false,
                 "prompt_cache_key":"pk","reasoning":{"effort":"high","summary":"auto"}}
                """, OpenAiResponsesRequest.class);

        Map<String, Object> body = roundTrip(dto);

        @SuppressWarnings("unchecked")
        Map<String, Object> text = (Map<String, Object>) body.get("text");
        @SuppressWarnings("unchecked")
        Map<String, Object> format = (Map<String, Object>) text.get("format");
        assertEquals("json_schema", format.get("type"));
        assertEquals("s", format.get("name"));
        assertEquals("object", ((Map<?, ?>) format.get("schema")).get("type"));
        assertEquals("low", text.get("verbosity"));
        assertEquals(List.of("reasoning.encrypted_content"), body.get("include"));
        assertEquals("auto", body.get("truncation"));
        assertFalse((Boolean) body.get("store"));
        assertEquals("pk", body.get("prompt_cache_key"));
    }

    @Test
    void geminiKeepsGenerationToolAndPartFields() throws Exception {
        GeminiGenerateContentRequest dto = mapper.readValue("""
                {"contents":[{"role":"model","parts":[{"functionCall":{"name":"f","args":{}},
                            "thoughtSignature":"sig"},
                           {"executableCode":{"language":"PYTHON","code":"print(1)"}}]}],
                 "generationConfig":{"temperature":0.2,"seed":11,"thinkingConfig":{"thinkingBudget":0},
                     "responseModalities":["TEXT"],"speechConfig":{"voiceConfig":{"prebuiltVoiceConfig":{"voiceName":"Kore"}}}},
                 "tools":[{"urlContext":{},"functionDeclarations":[{"name":"f","behavior":"BLOCKING",
                            "parametersJsonSchema":{"type":"object"}}]}],
                 "toolConfig":{"functionCallingConfig":{"mode":"VALIDATED"}}}
                """, GeminiGenerateContentRequest.class);

        Map<String, Object> body = roundTrip(dto);

        @SuppressWarnings("unchecked")
        Map<String, Object> generationConfig = (Map<String, Object>) body.get("generationConfig");
        assertEquals(0.2, ((Number) generationConfig.get("temperature")).doubleValue());
        assertEquals(11, generationConfig.get("seed"));
        assertEquals(0, ((Map<?, ?>) generationConfig.get("thinkingConfig")).get("thinkingBudget"));
        assertEquals(List.of("TEXT"), generationConfig.get("responseModalities"));
        assertTrue(generationConfig.containsKey("speechConfig"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) body.get("tools");
        assertTrue(tools.getFirst().containsKey("urlContext"));
        @SuppressWarnings("unchecked")
        Map<String, Object> declaration = ((List<Map<String, Object>>) tools.getFirst().get("functionDeclarations")).getFirst();
        assertEquals("BLOCKING", declaration.get("behavior"));
        assertEquals("object", ((Map<?, ?>) declaration.get("parametersJsonSchema")).get("type"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> parts = (List<Map<String, Object>>) ((List<Map<String, Object>>) body.get("contents")).getFirst().get("parts");
        assertEquals("sig", parts.getFirst().get("thoughtSignature"));
        assertTrue(parts.get(1).containsKey("executableCode"));
        assertEquals("VALIDATED", ((Map<?, ?>) ((Map<?, ?>) body.get("toolConfig")).get("functionCallingConfig")).get("mode"));
    }
}
