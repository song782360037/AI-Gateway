package com.code.aigateway.admin.audit;

import com.code.aigateway.admin.model.dataobject.AdminOperationLogDO;
import com.code.aigateway.config.GatewayProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 管理后台写操作审计过滤器。
 * <p>
 * 对 {@code /admin/**} 下的 POST/PUT/PATCH/DELETE 请求，在请求结束时异步写入一条审计记录：
 * 管理员（来自会话认证上下文，未认证为 anonymous）、来源 IP、规范化动作、响应状态与耗时。
 * 控制器可通过 {@link AdminAuditHolder} 补充业务对象与摘要。
 * </p>
 * <p>顺序在会话认证（-200）与 CSRF（-300）之后，以便读到认证上下文。</p>
 */
@Slf4j
@Component
@Order(-150)
@RequiredArgsConstructor
public class AdminOperationLogFilter implements WebFilter {

    private static final String ADMIN_PREFIX = "/admin";
    private static final Set<String> AUDITED_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    /** 以 POST 实现的只读操作（路径中包含任一片段即视为只读），不记审计 */
    private static final Set<String> READ_ONLY_SEGMENTS = Set.of(
            "list", "page", "detail", "evaluate", "stats", "status", "test-connection", "upstream-models");

    /** 以 POST 实现的只读操作（精确路径匹配；"options"/"simulate" 等词过于通用，不能作为片段匹配） */
    private static final Set<String> READ_ONLY_PATHS = Set.of(
            "/admin/route-preview/simulate", "/admin/route-preview/options",
            // Playground 试聊不修改任何配置，每条消息都记审计只会产生噪音
            "/admin/playground/stream", "/admin/playground/chat");

    private final AdminOperationLogService adminOperationLogService;
    private final GatewayProperties gatewayProperties;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String method = exchange.getRequest().getMethod().name();
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith(ADMIN_PREFIX) || !AUDITED_METHODS.contains(method) || isReadOnly(path)) {
            return chain.filter(exchange);
        }

        long start = System.currentTimeMillis();
        AdminAuditHolder.createIn(exchange);
        AtomicReference<String> adminRef = new AtomicReference<>("anonymous");
        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(auth -> auth != null && auth.getName() != null && !auth.getName().isBlank())
                .map(auth -> auth.getName())
                .defaultIfEmpty("anonymous")
                .flatMap(admin -> {
                    adminRef.set(admin);
                    return chain.filter(exchange);
                })
                .doOnError(errorRef::set)
                .doFinally(signal -> writeLog(exchange, adminRef.get(), start, errorRef.get()));
    }

    private boolean isReadOnly(String path) {
        String trimmed = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        if (READ_ONLY_PATHS.contains(trimmed)) {
            return true;
        }
        String normalized = "/" + trimmed + "/";
        for (String segment : READ_ONLY_SEGMENTS) {
            if (normalized.contains("/" + segment + "/")) {
                return true;
            }
        }
        return false;
    }

    private void writeLog(ServerWebExchange exchange, String admin, long start, Throwable error) {
        try {
            ServerHttpRequest request = exchange.getRequest();
            String path = truncate(request.getPath().value(), 512);
            String[] segments = path.substring(ADMIN_PREFIX.length()).replaceAll("^/+", "").split("/");
            AdminOperationLogDO record = AdminOperationLogService.newRecord(admin, request.getMethod().name(), path, actionOf(segments));

            AdminAuditHolder holder = AdminAuditHolder.from(exchange);
            if (holder != null) {
                record.setTargetType(holder.getTargetType());
                record.setTargetName(holder.getTargetName());
                record.setSummary(holder.getSummary());
                record.setTargetId(holder.getTargetId() != null ? holder.getTargetId() : trailingId(segments));
            }

            record.setClientIp(resolveClientIp(request));
            record.setDurationMs(System.currentTimeMillis() - start);
            Integer status = exchange.getResponse().getStatusCode() != null
                    ? exchange.getResponse().getStatusCode().value() : null;
            record.setStatusCode(status);
            boolean success = error == null && status != null && status < 400;
            record.setSuccess(success);
            if (!success) {
                String message = error != null ? error.getMessage() : ("HTTP " + status);
                record.setErrorMessage(truncate(message, 1024));
            }
            adminOperationLogService.recordAsync(record);
        } catch (Exception ex) {
            log.error("[审计日志] 组装审计记录失败: path={}", exchange.getRequest().getPath(), ex);
        }
    }

    /**
     * 路径到规范化动作：去掉 /admin 前缀与末尾数字 ID，其余段用下划线连接并大写。
     * 例：/admin/provider-config/delete/5 → PROVIDER-CONFIG_DELETE；/admin/auto-route-config/candidate/add → AUTO-ROUTE-CONFIG_CANDIDATE_ADD
     * （超过三段时保留最后三段）
     */
    static String actionOf(String... segments) {
        List<String> parts = new java.util.ArrayList<>();
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.isEmpty() || segment.isBlank()) {
                continue;
            }
            boolean last = i == segments.length - 1;
            if (last && segment.chars().allMatch(Character::isDigit)) {
                break;
            }
            parts.add(segment.toUpperCase());
        }
        if (parts.isEmpty()) {
            return "UNKNOWN";
        }
        return String.join("_", parts.subList(Math.max(0, parts.size() - 3), parts.size()));
    }

    private static String trailingId(String[] segments) {
        if (segments.length == 0) {
            return null;
        }
        String last = segments[segments.length - 1];
        return !last.isEmpty() && last.chars().allMatch(Character::isDigit) ? last : null;
    }

    /**
     * 仅在信任反向代理（gateway.admin-auth.trust-forwarded-headers=true）时读取 X-Forwarded-For，
     * 否则直接使用 TCP 对端地址，避免审计日志中的来源 IP 被伪造头污染。
     */
    String resolveClientIp(ServerHttpRequest request) {
        String forwardedFor = gatewayProperties.getAdminAuth() != null
                && gatewayProperties.getAdminAuth().isTrustForwardedHeaders()
                ? request.getHeaders().getFirst("X-Forwarded-For") : null;
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            int comma = forwardedFor.indexOf(',');
            return (comma >= 0 ? forwardedFor.substring(0, comma) : forwardedFor).trim();
        }
        InetSocketAddress remote = request.getRemoteAddress();
        return remote != null && remote.getAddress() != null ? remote.getAddress().getHostAddress() : "unknown";
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String cleaned = value.replaceAll("\\s+", " ").trim();
        return cleaned.length() > max ? cleaned.substring(0, max) : cleaned;
    }
}
