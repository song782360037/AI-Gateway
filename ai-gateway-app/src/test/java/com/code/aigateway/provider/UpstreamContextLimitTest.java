package com.code.aigateway.provider;

import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.provider.anthropic.AnthropicProviderClient;
import com.code.aigateway.provider.gemini.GeminiProviderClient;
import com.code.aigateway.sdk.error.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;

import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Verify HTTP and in-band errors classify the same provider payload consistently. */
class UpstreamContextLimitTest {
    private final ObjectMapper mapper = new ObjectMapper();

    static Stream<Arguments> examples() {
        var anthropic = Map.of("type", "invalid_request_error", "message", "prompt is too long: 204858 tokens > 200000 maximum");
        var gemini = Map.of("status", "INVALID_ARGUMENT", "code", 400, "message",
                "The input token count (131601) exceeds the maximum number of tokens allowed (131072).");
        return Stream.of(
                Arguments.of(ProviderType.ANTHROPIC, anthropic, true),
                Arguments.of(ProviderType.GEMINI, gemini, true),
                Arguments.of(ProviderType.ANTHROPIC, gemini, false),
                Arguments.of(ProviderType.GEMINI, anthropic, false),
                Arguments.of(ProviderType.ANTHROPIC, Map.of("type", "api_error", "message", anthropic.get("message")), false),
                Arguments.of(ProviderType.GEMINI, Map.of("status", "INTERNAL", "message", gemini.get("message")), false),
                Arguments.of(ProviderType.ANTHROPIC, Map.of("type", "invalid_request_error",
                        "message", "max_tokens must be positive"), false),
                Arguments.of(ProviderType.GEMINI, Map.of("status", "INVALID_ARGUMENT",
                        "message", "Requested output token limit is invalid"), false),
                Arguments.of(ProviderType.ANTHROPIC, Map.of("type", "private-type-sentinel",
                        "code", "context_length_exceeded", "message", "private-body-sentinel"), true));
    }

    @ParameterizedTest
    @MethodSource("examples")
    void classifiesHttpAndInBandErrors(ProviderType type, Map<String, Object> detail, boolean limit) throws Exception {
        AbstractProviderClient client = type == ProviderType.ANTHROPIC
                ? new AnthropicProviderClient(null, mapper, null, null, null)
                : new GeminiProviderClient(null, mapper, null, null, null);
        var config = new AbstractProviderClient.ProviderRuntimeConfig("upstream", "", "", 30, 0, 0, 0, Map.of());
        var streamError = client.upstreamEventError(mapper.valueToTree(detail), "stream error");
        assertThat(streamError.getErrorCode()).isEqualTo(limit ? ErrorCode.CONTEXT_LENGTH_EXCEEDED : ErrorCode.PROVIDER_ERROR);
        for (var status : new HttpStatus[] {HttpStatus.BAD_REQUEST, HttpStatus.valueOf(422)}) {
            var response = ClientResponse.create(status).header("Content-Type", "application/json")
                    .body(mapper.writeValueAsString(Map.of("error", detail))).build();
            var error = (GatewayException) client.mapErrorResponse(response, config).block();
            assertThat(error).isNotNull();
            assertThat(error.getUpstreamHttpStatus()).isEqualTo(status.value());
            assertThat(error.getErrorCode()).isEqualTo(limit ? ErrorCode.CONTEXT_LENGTH_EXCEEDED : ErrorCode.PROVIDER_BAD_REQUEST);
            if (limit) {
                assertThat(error.getMessage()).isEqualTo("The model's context window was exceeded. Shorten the conversation and retry.");
                assertThat(streamError.getMessage()).isEqualTo(error.getMessage());
                assertThat(error.getUpstreamErrorType()).isEqualTo("context_length_exceeded");
            } else {
                assertThat(error.getMessage()).isEqualTo(detail.get("message"));
            }
        }
    }
}
