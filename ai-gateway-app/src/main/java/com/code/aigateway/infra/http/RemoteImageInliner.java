package com.code.aigateway.infra.http;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 远程图片内联器：把跨协议请求中的 http(s) 图片 URL 拉取为 base64，供只接受内联数据的上游（Gemini）使用。
 * <p>
 * 安全控制（SSRF 防护）：
 * </p>
 * <ul>
 *   <li>仅允许 http/https；解析主机名后拒绝环回、私网、链路本地、组播与未指定地址，每一跳重定向都重新校验</li>
 *   <li>重定向最多 3 跳，客户端不自动跟随（手动校验 Location）</li>
 *   <li>响应体按 {@code max-bytes} 限制读取，超限直接放弃；仅接受 {@code image/*}</li>
 *   <li>拉取失败只记录日志并跳过该图片（回退为 URL 引用），不影响主请求</li>
 * </ul>
 * 注意：主机名校验与实际连接之间存在 DNS 重绑定的理论窗口，生产环境建议在上游出口同时做网络层限制。
 */
@Slf4j
@Component
public class RemoteImageInliner {

    private static final int MAX_REDIRECTS = 3;
    private static final int CONCURRENCY = 4;

    private final WebClient webClient;
    private final long maxBytes;
    private final Duration timeout;
    private final boolean enabled;

    public RemoteImageInliner(
            @Value("${gateway.http-client.remote-image.enabled:true}") boolean enabled,
            @Value("${gateway.http-client.remote-image.max-bytes:5242880}") long maxBytes,
            @Value("${gateway.http-client.remote-image.timeout-ms:10000}") long timeoutMs) {
        this.enabled = enabled;
        this.maxBytes = Math.max(1, maxBytes);
        this.timeout = Duration.ofMillis(Math.max(100, timeoutMs));
        HttpClient httpClient = HttpClient.create(ConnectionProvider.create("remote-image"))
                .followRedirect(false)
                .responseTimeout(this.timeout);
        this.webClient = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .codecs(codecs -> codecs.defaultCodecs()
                        .maxInMemorySize((int) Math.min(Integer.MAX_VALUE, this.maxBytes + 1024)))
                .build();
    }

    /**
     * 拉取给定 URL 并返回 url → base64 的映射；失败或被拒绝的 URL 不会出现在结果中。
     */
    public Mono<Map<String, String>> inline(Collection<String> urls) {
        Set<String> distinct = urls == null ? Set.of() : urls.stream()
                .filter(u -> u != null && !u.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!enabled || distinct.isEmpty()) {
            return Mono.just(Map.of());
        }
        return Flux.fromIterable(distinct)
                .flatMap(url -> Mono.fromCallable(() -> validate(url))
                        .flatMap(uri -> fetch(uri, 0))
                        .map(bytes -> Map.entry(url, Base64.getEncoder().encodeToString(bytes)))
                        .onErrorResume(ex -> {
                            log.warn("[远程图片] 拉取失败，回退为 URL 引用: url={}, reason={}", url, ex.getMessage());
                            return Mono.empty();
                        }), CONCURRENCY)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue, LinkedHashMap::new)
                .defaultIfEmpty(Map.of());
    }

    private Mono<byte[]> fetch(URI uri, int redirectCount) {
        return webClient.get()
                .uri(uri)
                .accept(MediaType.parseMediaType("image/*"))
                .exchangeToFlux(response -> {
                    int status = response.statusCode().value();
                    if (status >= 300 && status < 400) {
                        String location = response.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION);
                        return response.releaseBody()
                                .then(Mono.defer(() -> {
                                    if (location == null || redirectCount >= MAX_REDIRECTS) {
                                        return Mono.error(new IllegalStateException("too many redirects or missing Location"));
                                    }
                                    return Mono.fromCallable(() -> resolveRedirect(uri, location))
                                            .flatMap(next -> fetch(URI.create(next), redirectCount + 1));
                                }))
                                .flux();
                    }
                    if (status >= 400) {
                        return response.releaseBody()
                                .then(Mono.<byte[]>error(new IllegalStateException("HTTP " + status)))
                                .flux();
                    }
                    MediaType type = response.headers().asHttpHeaders().getContentType();
                    if (type == null || !"image".equals(type.getType())) {
                        return response.releaseBody()
                                .then(Mono.<byte[]>error(new IllegalStateException("unsupported content type: " + type)))
                                .flux();
                    }
                    long length = response.headers().asHttpHeaders().getContentLength();
                    if (length > maxBytes) {
                        return response.releaseBody()
                                .then(Mono.<byte[]>error(new IllegalStateException("image too large: " + length + " bytes")))
                                .flux();
                    }
                    return DataBufferUtils.join(response.bodyToFlux(DataBuffer.class), (int) maxBytes)
                            .map(buffer -> {
                                try {
                                    byte[] bytes = new byte[buffer.readableByteCount()];
                                    buffer.read(bytes);
                                    return bytes;
                                } finally {
                                    DataBufferUtils.release(buffer);
                                }
                            })
                            .flux();
                })
                .next()
                .timeout(timeout);
    }

    /** 校验协议与目标地址，拒绝指向内网的请求 */
    static URI validate(String url) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("invalid url: " + url);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("only http(s) urls are allowed: " + url);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("url has no host: " + url);
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (isBlocked(address)) {
                    throw new IllegalArgumentException("remote image host resolves to a non-public address: " + host);
                }
            }
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException("unresolvable host: " + host);
        }
        return uri;
    }

    static boolean isBlocked(InetAddress address) {
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            // 100.64.0.0/10（运营商级 NAT）与云厂商元数据地址 169.254.169.254 均视为内网
            boolean cgnat = (raw[0] & 0xFF) == 100 && (raw[1] & 0xFF) >= 64 && (raw[1] & 0xFF) <= 127;
            if (cgnat) {
                return true;
            }
        } else if (raw.length == 16) {
            // fc00::/7 唯一本地地址
            if ((raw[0] & 0xFE) == 0xFC) {
                return true;
            }
        }
        return address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress();
    }

    /** 解析重定向 Location（可为相对路径）并重新校验 */
    static String resolveRedirect(URI base, String location) {
        return validate(base.resolve(location).toString()).toString();
    }
}
