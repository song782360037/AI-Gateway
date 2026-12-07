package com.code.aigateway.infra.http;

import io.netty.channel.ChannelOption;
import jakarta.annotation.PreDestroy;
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
import reactor.core.scheduler.Schedulers;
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
 * 远程图片内联器：把跨协议请求中的 http(s) 图片 URL 拉取为 base64（并保留真实 MIME 类型），
 * 供只接受内联数据的上游（Gemini）使用。
 * <p>
 * 安全与稳定性控制：
 * <ul>
 *   <li>仅允许 http/https；DNS 解析切至 boundedElastic 避免阻塞 Netty EventLoop</li>
 *   <li>拒绝环回、私网、链路本地、组播、CGNAT(100.64/10)、保留段(0/8,192.0.0/24,198.18/15,240/4)与 ULA(fc00::/7)</li>
 *   <li>重定向最多 3 跳，逐跳重校验；整条拉取链受单次 timeout 与单请求图片数上限保护</li>
 *   <li>受控连接池并在容器停机时优雅释放</li>
 * </ul>
 */
@Slf4j
@Component
public class RemoteImageInliner {

    private static final int MAX_REDIRECTS = 3;
    private static final int CONCURRENCY = 4;
    private static final int DEFAULT_MAX_IMAGES = 16;

    /** 拉取成功的内联图片结果（保留上游真实 Content-Type） */
    public record InlinedImage(String base64, String mimeType) {}

    private final ConnectionProvider connectionProvider;
    private final WebClient webClient;
    private final long maxBytes;
    private final Duration timeout;
    private final int maxImages;
    private final boolean enabled;

    @org.springframework.beans.factory.annotation.Autowired
    public RemoteImageInliner(
            @Value("${gateway.http-client.remote-image.enabled:true}") boolean enabled,
            @Value("${gateway.http-client.remote-image.max-bytes:5242880}") long maxBytes,
            @Value("${gateway.http-client.remote-image.timeout-ms:10000}") long timeoutMs) {
        this(enabled, maxBytes, timeoutMs, DEFAULT_MAX_IMAGES);
    }

    public RemoteImageInliner(boolean enabled, long maxBytes, long timeoutMs, int maxImages) {
        this.enabled = enabled;
        this.maxBytes = Math.max(1, maxBytes);
        this.timeout = Duration.ofMillis(Math.max(100, timeoutMs));
        this.maxImages = Math.max(1, maxImages);
        this.connectionProvider = ConnectionProvider.builder("remote-image")
                .maxConnections(32)
                .pendingAcquireTimeout(Duration.ofSeconds(5))
                .maxIdleTime(Duration.ofSeconds(30))
                .maxLifeTime(Duration.ofMinutes(5))
                .evictInBackground(Duration.ofSeconds(30))
                .build();
        int connectTimeoutMs = (int) Math.min(5000L, Math.max(1000L, timeoutMs));
        HttpClient httpClient = HttpClient.create(this.connectionProvider)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMs)
                .followRedirect(false)
                .responseTimeout(this.timeout);
        this.webClient = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .codecs(codecs -> codecs.defaultCodecs()
                        .maxInMemorySize((int) Math.min(Integer.MAX_VALUE, this.maxBytes + 1024)))
                .build();
    }

    @PreDestroy
    public void destroy() {
        connectionProvider.disposeLater().subscribe(
                null,
                ex -> log.debug("[远程图片] 连接池释放异常: {}", ex.getMessage()));
    }

    /**
     * 拉取给定 URL 并返回 url → base64 的映射（向后兼容接口）。
     */
    public Mono<Map<String, String>> inline(Collection<String> urls) {
        return inlineWithMime(urls).map(map -> {
            Map<String, String> result = new LinkedHashMap<>();
            map.forEach((k, v) -> result.put(k, v.base64()));
            return result;
        });
    }

    /**
     * 拉取给定 URL 并返回 url → (base64, mimeType) 的映射；失败或被拒绝的 URL 不会出现在结果中。
     */
    public Mono<Map<String, InlinedImage>> inlineWithMime(Collection<String> urls) {
        Set<String> distinct = urls == null ? Set.of() : urls.stream()
                .filter(u -> u != null && !u.isBlank())
                .limit(maxImages)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!enabled || distinct.isEmpty()) {
            return Mono.just(Map.of());
        }
        return Flux.fromIterable(distinct)
                .flatMap(url -> Mono.fromCallable(() -> validate(url))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMap(uri -> fetch(uri, 0))
                        .timeout(timeout)
                        .map(img -> Map.entry(url, img))
                        .onErrorResume(ex -> {
                            log.warn("[远程图片] 拉取失败，回退为 URL 引用: url={}, reason={}", url, ex.getMessage());
                            return Mono.empty();
                        }), CONCURRENCY)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue, LinkedHashMap::new)
                .defaultIfEmpty(Map.of());
    }

    private Mono<InlinedImage> fetch(URI uri, int redirectCount) {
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
                                            .subscribeOn(Schedulers.boundedElastic())
                                            .flatMap(next -> fetch(URI.create(next), redirectCount + 1));
                                }))
                                .flux();
                    }
                    if (status >= 400) {
                        return response.releaseBody()
                                .then(Mono.<InlinedImage>error(new IllegalStateException("HTTP " + status)))
                                .flux();
                    }
                    MediaType type = response.headers().asHttpHeaders().getContentType();
                    if (type == null || !"image".equals(type.getType())) {
                        return response.releaseBody()
                                .then(Mono.<InlinedImage>error(new IllegalStateException("unsupported content type: " + type)))
                                .flux();
                    }
                    String mimeType = type.getType() + "/" + type.getSubtype();
                    long length = response.headers().asHttpHeaders().getContentLength();
                    if (length > maxBytes) {
                        return response.releaseBody()
                                .then(Mono.<InlinedImage>error(new IllegalStateException("image too large: " + length + " bytes")))
                                .flux();
                    }
                    return DataBufferUtils.join(response.bodyToFlux(DataBuffer.class), (int) maxBytes)
                            .map(buffer -> {
                                try {
                                    byte[] bytes = new byte[buffer.readableByteCount()];
                                    buffer.read(bytes);
                                    return new InlinedImage(Base64.getEncoder().encodeToString(bytes), mimeType);
                                } finally {
                                    DataBufferUtils.release(buffer);
                                }
                            })
                            .flux();
                })
                .next();
    }

    /** 校验协议与目标地址，拒绝指向内网/保留段的请求 */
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
            if (isBlockedIpv4Bytes(raw, 0)) {
                return true;
            }
        } else if (raw.length == 16) {
            // fc00::/7 唯一本地地址
            if ((raw[0] & 0xFE) == 0xFC) {
                return true;
            }
            // IPv4-mapped IPv6 (::ffff:a.b.c.d)
            boolean ipv4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    ipv4Mapped = false;
                    break;
                }
            }
            if (ipv4Mapped && (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF) {
                if (isBlockedIpv4Bytes(raw, 12)) {
                    return true;
                }
            }
        }
        return address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress();
    }

    private static boolean isBlockedIpv4Bytes(byte[] raw, int offset) {
        int b0 = raw[offset] & 0xFF;
        int b1 = raw[offset + 1] & 0xFF;
        int b2 = raw[offset + 2] & 0xFF;
        // 0.0.0.0/8 ("this network")
        if (b0 == 0) return true;
        // 10.0.0.0/8, 127.0.0.0/8
        if (b0 == 10 || b0 == 127) return true;
        // 100.64.0.0/10 (CGNAT)
        if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
        // 169.254.0.0/16 (link-local / cloud metadata)
        if (b0 == 169 && b1 == 254) return true;
        // 172.16.0.0/12
        if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
        // 192.0.0.0/24 (IETF protocol assignments) & 192.168.0.0/16
        if (b0 == 192 && ((b1 == 0 && b2 == 0) || b1 == 168)) return true;
        // 198.18.0.0/15 (benchmarking)
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;
        // 224.0.0.0/4 (multicast) & 240.0.0.0/4 (reserved / broadcast)
        return b0 >= 224;
    }

    /** 解析重定向 Location（可为相对路径）并重新校验 */
    static String resolveRedirect(URI base, String location) {
        return validate(base.resolve(location).toString()).toString();
    }
}
