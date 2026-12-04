package com.code.aigateway.core.controller;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 延迟提交 HTTP 200 的流式响应桥接工具。
 * <p>
 * 借鉴 LiteLLM / OpenRouter / Higress 最佳实践，解决 SSE/NDJSON 的“HTTP 200 陷阱”：
 * 在上游真正产出首帧之前绝不提前提交 HTTP 200；若在首帧到达前发生上游 400/401/429/5xx、
 * 熔断 OPEN 或超时，错误会直接回传给 {@code GlobalExceptionHandler}，返回真实 HTTP 状态码与
 * {@code Retry-After} 响应头，使 OpenAI / Anthropic / Gemini 官方 SDK 能够准确分类并自动重试。
 * </p>
 * <p>
 * 首帧到达后提交 HTTP 200，并通过单订阅无竞争桥接转发后续帧，同时将下游取消信号实时传播给上游释放连接。
 * </p>
 */
public final class DeferredStreamResponse {

    private DeferredStreamResponse() {
    }

    public static <T> Mono<ResponseEntity<?>> wrap(Flux<T> source, MediaType contentType) {
        return Mono.defer(() -> {
            Sinks.One<ResponseEntity<?>> responseSink = Sinks.one();
            Sinks.Many<T> bodySink = Sinks.many().unicast().onBackpressureBuffer();
            AtomicBoolean committed = new AtomicBoolean(false);
            AtomicBoolean clientCancelled = new AtomicBoolean(false);

            final Disposable[] upstreamHolder = new Disposable[1];

            Flux<T> bodyFlux = bodySink.asFlux()
                    .doOnCancel(() -> {
                        clientCancelled.set(true);
                        Disposable upstream = upstreamHolder[0];
                        if (upstream != null && !upstream.isDisposed()) {
                            upstream.dispose();
                        }
                    });

            upstreamHolder[0] = source.subscribe(
                    item -> {
                        bodySink.tryEmitNext(item);
                        if (committed.compareAndSet(false, true)) {
                            responseSink.tryEmitValue(ResponseEntity.ok()
                                    .contentType(contentType)
                                    .body(bodyFlux));
                        }
                    },
                    err -> {
                        if (committed.compareAndSet(false, true)) {
                            responseSink.tryEmitError(err);
                        } else {
                            bodySink.tryEmitError(err);
                        }
                    },
                    () -> {
                        bodySink.tryEmitComplete();
                        if (committed.compareAndSet(false, true)) {
                            responseSink.tryEmitValue(ResponseEntity.ok()
                                    .contentType(contentType)
                                    .body(bodyFlux));
                        }
                    }
            );

            return responseSink.asMono()
                    .doOnCancel(() -> {
                        if (!committed.get()) {
                            clientCancelled.set(true);
                            Disposable upstream = upstreamHolder[0];
                            if (upstream != null && !upstream.isDisposed()) {
                                upstream.dispose();
                            }
                        }
                    });
        });
    }
}
