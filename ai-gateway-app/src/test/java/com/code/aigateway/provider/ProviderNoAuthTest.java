package com.code.aigateway.provider;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.GatewayMetadataKeys;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.provider.anthropic.AnthropicProviderClient;
import com.code.aigateway.provider.gemini.GeminiProviderClient;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 无需 Key（authMode=NONE）的 Provider 认证行为单元测试
 *
 * <p>覆盖：Key 为空时不发送认证头、有 Key 时按各协议自身方式发送；
 * 运行时配置仅对显式标记 NONE 的请求放行空 Key，漏配 Key 仍然报错。</p>
 */
class ProviderNoAuthTest {

    /** 各 Provider 客户端（默认 Bearer / Anthropic / Gemini 三种认证方式） */
    static Stream<AbstractProviderClient> clients() {
        return Stream.of(
                new StubOpenAiClient(),
                new AnthropicProviderClient(null, new ObjectMapper(), new GatewayProperties(), null, null),
                new GeminiProviderClient(null, new ObjectMapper(), new GatewayProperties(), null, null)
        );
    }

    /** 通过自定义 ExchangeFunction 发起一次请求，捕获实际发出的请求头（名称小写） */
    private static Map<String, String> captureHeaders(AbstractProviderClient client, String apiKey) {
        AtomicReference<ClientRequest> captured = new AtomicReference<>();
        WebClient.Builder builder = WebClient.builder().exchangeFunction(request -> {
            captured.set(request);
            return Mono.just(ClientResponse.create(HttpStatus.OK).build());
        });
        client.applyAuthHeader(builder, apiKey);
        builder.build().get().uri("http://localhost/test").exchangeToMono(Mono::just).block();
        ClientRequest request = captured.get();
        Map<String, String> headers = new HashMap<>();
        request.headers().forEach((name, values) -> headers.put(name.toLowerCase(), String.join(",", values)));
        return headers;
    }

    @ParameterizedTest(name = "{0} 有 Key 时发送认证头")
    @MethodSource("clients")
    @DisplayName("有 Key 时按协议自身方式发送认证头")
    void sendsAuthHeaderWhenKeyPresent(AbstractProviderClient client) {
        Map<String, String> headers = captureHeaders(client, "sk-secret");

        assertTrue(headers.values().stream().anyMatch(v -> v.endsWith("sk-secret")),
                "应携带 API Key，实际请求头: " + headers);
    }

    @ParameterizedTest(name = "{0} 无 Key 时不发送认证头")
    @MethodSource("clients")
    @DisplayName("无需 Key（Key 为空）时不发送任何认证头")
    void noAuthHeaderWhenKeyBlank(AbstractProviderClient client) {
        Map<String, String> headers = captureHeaders(client, "");

        assertFalse(headers.containsKey(HttpHeaders.AUTHORIZATION.toLowerCase()));
        assertFalse(headers.containsKey("x-api-key"));
        assertFalse(headers.containsKey("x-goog-api-key"));
    }

    @Test
    @DisplayName("authMode=NONE 时允许 Key 为空")
    void resolveRuntimeConfigAllowsBlankKeyWhenNoAuth() {
        AbstractProviderClient.ProviderRuntimeConfig config =
                new StubOpenAiClient().resolve(buildRequest("", "NONE"));

        assertEquals("", config.apiKey());
        assertEquals("ollama", config.providerName());
    }

    @Test
    @DisplayName("authMode=NONE 时忽略路由层误传的 Key，保证不携带认证头")
    void resolveRuntimeConfigDropsKeyWhenNoAuth() {
        AbstractProviderClient.ProviderRuntimeConfig config =
                new StubOpenAiClient().resolve(buildRequest("sk-should-be-ignored", "NONE"));

        assertEquals("", config.apiKey());
    }

    @Test
    @DisplayName("未标记 NONE 且 Key 为空时仍报 PROVIDER_NOT_FOUND（漏配保护）")
    void resolveRuntimeConfigRejectsBlankKeyWithoutNoAuth() {
        StubOpenAiClient client = new StubOpenAiClient();
        UnifiedRequest request = buildRequest(null, "API_KEY");

        GatewayException ex = assertThrows(GatewayException.class, () -> client.resolve(request));
        assertEquals(ErrorCode.PROVIDER_NOT_FOUND, ex.getErrorCode());
    }

    private static UnifiedRequest buildRequest(String apiKey, String authMode) {
        UnifiedRequest request = new UnifiedRequest();
        request.setModel("llama3");
        UnifiedRequest.ProviderExecutionContext ctx = new UnifiedRequest.ProviderExecutionContext();
        ctx.setProviderName("ollama");
        ctx.setProviderBaseUrl("http://localhost:11434");
        ctx.setProviderApiKey(apiKey);
        request.setExecutionContext(ctx);
        Map<String, Object> internalContext = new HashMap<>();
        internalContext.put(GatewayMetadataKeys.PROVIDER_AUTH_MODE, authMode);
        request.setInternalContext(internalContext);
        return request;
    }

    /** 最小可实例化的 Provider 客户端（默认 Bearer 认证） */
    static class StubOpenAiClient extends AbstractProviderClient {
        StubOpenAiClient() {
            super(null, new ObjectMapper(), new GatewayProperties(), null);
        }

        @Override
        public ProviderType getProviderType() {
            return ProviderType.OPENAI;
        }

        @Override
        public Mono<com.code.aigateway.sdk.model.UnifiedResponse> chat(UnifiedRequest request) {
            return Mono.empty();
        }

        @Override
        public Flux<com.code.aigateway.sdk.model.UnifiedStreamEvent> streamChat(UnifiedRequest request) {
            return Flux.empty();
        }

        ProviderRuntimeConfig resolve(UnifiedRequest request) {
            return resolveRuntimeConfig(request);
        }
    }
}
