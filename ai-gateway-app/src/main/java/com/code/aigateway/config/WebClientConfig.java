package com.code.aigateway.config;

import io.netty.channel.ChannelOption;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.transport.ProxyProvider;

import java.time.Duration;

/**
 * WebClient 配置类
 * <p>
 * 配置共享的 HTTP 传输层基础设施：连接池、后台驱逐失效空闲连接、Micrometer 指标上报、
 * TCP Keepalive/NoDelay、压缩与可选 HTTP/SOCKS5 代理。
 * </p>
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class WebClientConfig {

    private final GatewayProperties gatewayProperties;

    @Bean
    public ReactorClientHttpConnector reactorClientHttpConnector() {
        GatewayProperties.HttpClientProperties props = gatewayProperties.getHttpClient() != null
                ? gatewayProperties.getHttpClient()
                : new GatewayProperties.HttpClientProperties();

        ConnectionProvider.Builder poolBuilder = ConnectionProvider.builder("ai-gateway-pool")
                .maxConnections(props.getMaxConnections())
                .pendingAcquireTimeout(Duration.ofMillis(props.getPendingAcquireTimeoutMs()))
                .maxIdleTime(Duration.ofMillis(props.getMaxIdleTimeMs()))
                .maxLifeTime(Duration.ofMillis(props.getMaxLifeTimeMs()))
                // 开启连接池指标，供 SystemMonitorService 与 Prometheus 采集活跃/空闲/等待连接数
                .metrics(true);
        if (props.getEvictInBackgroundMs() > 0) {
            // 后台主动清理过期空闲连接，大幅降低 Keep-Alive 复用引发 PrematureCloseException 的概率
            poolBuilder.evictInBackground(Duration.ofMillis(props.getEvictInBackgroundMs()));
        }
        ConnectionProvider connectionProvider = poolBuilder.build();

        HttpClient httpClient = HttpClient.create(connectionProvider)
                .compress(true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, props.getConnectTimeoutMs())
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.TCP_NODELAY, true)
                .responseTimeout(props.getResponseTimeoutMs() > 0
                        ? Duration.ofMillis(props.getResponseTimeoutMs()) : null);

        if (props.getProxyHost() != null && !props.getProxyHost().isBlank() && props.getProxyPort() > 0) {
            ProxyProvider.Proxy proxyType = "SOCKS5".equalsIgnoreCase(props.getProxyType())
                    ? ProxyProvider.Proxy.SOCKS5 : ProxyProvider.Proxy.HTTP;
            httpClient = httpClient.proxy(spec -> {
                ProxyProvider.Builder builder = spec.type(proxyType)
                        .host(props.getProxyHost().trim())
                        .port(props.getProxyPort());
                if (props.getProxyUsername() != null && !props.getProxyUsername().isBlank()) {
                    builder.username(props.getProxyUsername())
                            .password(u -> props.getProxyPassword() != null ? props.getProxyPassword() : "");
                }
            });
            log.info("[WebClient] 已启用出口代理: type={}, host={}, port={}",
                    proxyType, props.getProxyHost(), props.getProxyPort());
        }

        log.info("[WebClient] 连接池已配置: maxConnections={}, connectTimeout={}ms, evictInBackground={}ms, metrics=true",
                props.getMaxConnections(), props.getConnectTimeoutMs(), props.getEvictInBackgroundMs());

        return new ReactorClientHttpConnector(httpClient);
    }
}
