package com.code.aigateway.sdk.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一请求模型的序列化边界：客户端 metadata 可序列化，网关内部上下文与运行时 Key 永不序列化。
 */
class UnifiedRequestSerializationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void internalContextAndRuntimeApiKeyAreNeverSerialized() throws Exception {
        UnifiedRequest request = new UnifiedRequest();
        request.setModel("m");
        request.setMessages(List.of());
        request.setMetadata(Map.of("user_id", "u1"));
        request.setInternalContext(Map.of("providerKeyEntries", List.of(Map.of("apiKey", "sk-upstream-secret"))));
        UnifiedRequest.ProviderExecutionContext ctx = new UnifiedRequest.ProviderExecutionContext();
        ctx.setProviderApiKey("sk-runtime-secret");
        ctx.setProviderName("p");
        request.setExecutionContext(ctx);

        String json = mapper.writeValueAsString(request);

        assertTrue(json.contains("\"user_id\":\"u1\""), "客户端 metadata 应可序列化");
        assertFalse(json.contains("sk-upstream-secret"), "内部上下文不得序列化");
        assertFalse(json.contains("internalContext"), "内部上下文字段不得出现");
        assertFalse(json.contains("sk-runtime-secret"), "运行时 API Key 不得序列化");
        assertFalse(json.contains("providerApiKey"), "providerApiKey 字段不得出现");
        assertFalse(request.toString().contains("sk-upstream-secret"), "toString 不得泄露内部上下文");
    }
}
