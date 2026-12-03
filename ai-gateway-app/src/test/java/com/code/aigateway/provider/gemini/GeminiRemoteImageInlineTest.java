package com.code.aigateway.provider.gemini;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;
import com.code.aigateway.infra.http.RemoteImageInliner;
import com.code.aigateway.provider.ProviderType;
import com.code.aigateway.provider.util.ProviderTestUtil;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** 跨协议 http 图片 URL → Gemini inlineData 的集成行为 */
class GeminiRemoteImageInlineTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer httpServer;
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private RemoteImageInliner inliner;

    @BeforeEach
    void setUp() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress(0), 0);
        httpServer.createContext("/", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = """
                    {"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],
                     "usageMetadata":{"promptTokenCount":1,"candidatesTokenCount":1,"totalTokenCount":2}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        httpServer.start();

        inliner = Mockito.mock(RemoteImageInliner.class);
    }

    @AfterEach
    void tearDown() {
        httpServer.stop(0);
    }

    private GeminiProviderClient client() {
        GatewayProperties properties = new GatewayProperties();
        GatewayProperties.ProviderProperties provider = new GatewayProperties.ProviderProperties();
        provider.setEnabled(true);
        provider.setBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        provider.setApiKey("k");
        provider.setTimeoutSeconds(10);
        properties.setProviders(Map.of("gemini", provider));
        return new GeminiProviderClient(new ReactorClientHttpConnector(), objectMapper, properties,
                ProviderTestUtil.noopCircuitBreakerManager(), new ReasoningSemanticMapper(), inliner);
    }

    private UnifiedRequest request(String protocol, String imageUrl) {
        UnifiedPart image = new UnifiedPart();
        image.setType("image");
        image.setUrl(imageUrl);
        image.setMimeType("image/jpeg");
        UnifiedMessage user = new UnifiedMessage();
        user.setRole("user");
        user.setParts(List.of(image));
        UnifiedRequest request = new UnifiedRequest();
        request.setModel("gemini-2.5-flash");
        request.setRequestProtocol(protocol);
        request.setMessages(List.of(user));
        request.setProvider("gemini");
        UnifiedRequest.ProviderExecutionContext ctx = new UnifiedRequest.ProviderExecutionContext();
        ctx.setProviderName("gemini");
        ctx.setProviderBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        request.setExecutionContext(ctx);
        return request;
    }

    @Test
    @DisplayName("OpenAI 客户端的 http 图片：拉取成功后以 inlineData 发送")
    void inlinesFetchedImage() throws Exception {
        Mockito.when(inliner.inline(List.of("https://img.example.com/a.jpg"))).thenReturn(
                reactor.core.publisher.Mono.just(Map.of("https://img.example.com/a.jpg", "QUJD")));

        client().chat(request("openai", "https://img.example.com/a.jpg")).block();

        JsonNode parts = objectMapper.readTree(requestBody.get()).path("contents").get(0).path("parts").get(0);
        assertThat(parts.has("fileData")).isFalse();
        assertThat(parts.path("inlineData").path("mimeType").asText()).isEqualTo("image/jpeg");
        assertThat(parts.path("inlineData").path("data").asText()).isEqualTo("QUJD");
    }

    @Test
    @DisplayName("拉取失败时回退为 fileData 引用")
    void fallsBackToFileDataWhenFetchFails() throws Exception {
        Mockito.when(inliner.inline(Mockito.anyCollection())).thenReturn(reactor.core.publisher.Mono.just(Map.of()));

        client().chat(request("openai", "https://img.example.com/a.jpg")).block();

        JsonNode parts = objectMapper.readTree(requestBody.get()).path("contents").get(0).path("parts").get(0);
        assertThat(parts.path("fileData").path("fileUri").asText()).isEqualTo("https://img.example.com/a.jpg");
    }

    @Test
    @DisplayName("Gemini 原生请求保持 fileUri，不触发拉取")
    void nativeGeminiKeepsFileUri() throws Exception {
        client().chat(request("gemini", "https://generativelanguage.googleapis.com/v1beta/files/abc")).block();

        Mockito.verify(inliner, Mockito.never()).inline(Mockito.anyCollection());
        JsonNode parts = objectMapper.readTree(requestBody.get()).path("contents").get(0).path("parts").get(0);
        assertThat(parts.path("fileData").path("fileUri").asText()).startsWith("https://generativelanguage");
    }
}
