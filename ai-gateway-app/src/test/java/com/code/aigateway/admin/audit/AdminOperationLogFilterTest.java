package com.code.aigateway.admin.audit;

import com.code.aigateway.admin.model.dataobject.AdminOperationLogDO;
import com.code.aigateway.config.GatewayProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class AdminOperationLogFilterTest {

    @Mock
    AdminOperationLogService adminOperationLogService;

    private AdminOperationLogFilter filter(boolean trustForwarded) {
        GatewayProperties properties = new GatewayProperties();
        GatewayProperties.AdminAuthProperties adminAuth = new GatewayProperties.AdminAuthProperties();
        adminAuth.setTrustForwardedHeaders(trustForwarded);
        properties.setAdminAuth(adminAuth);
        return new AdminOperationLogFilter(adminOperationLogService, properties);
    }

    private static MockServerWebExchange exchange(HttpMethod method, String path) {
        return MockServerWebExchange.from(MockServerHttpRequest.method(method, path).build());
    }

    @Nested
    class ActionOf {

        @Test
        @DisplayName("去掉末尾数字 ID，取最后三段并大写")
        void stripsTrailingIdAndUppercases() {
            assertThat(AdminOperationLogFilter.actionOf("provider-config", "delete", "5"))
                    .isEqualTo("PROVIDER-CONFIG_DELETE");
            assertThat(AdminOperationLogFilter.actionOf("auto-route-config", "candidate", "add"))
                    .isEqualTo("AUTO-ROUTE-CONFIG_CANDIDATE_ADD");
        }

        @Test
        @DisplayName("空路径返回 UNKNOWN")
        void unknown() {
            assertThat(AdminOperationLogFilter.actionOf()).isEqualTo("UNKNOWN");
        }
    }

    @Nested
    class Scope {

        @Test
        @DisplayName("GET 与非 /admin 路径不记审计")
        void skipsGetAndNonAdmin() {
            AtomicReference<AdminAuditHolder> seen = new AtomicReference<>();
            MockServerWebExchange get = exchange(HttpMethod.GET, "/admin/provider-config/1");
            StepVerifier.create(filter(false).filter(get, ex -> {
                seen.set(AdminAuditHolder.from(ex));
                return Mono.empty();
            })).verifyComplete();
            assertThat(seen.get()).isNull();

            StepVerifier.create(filter(false).filter(exchange(HttpMethod.POST, "/v1/chat/completions"),
                    ex -> Mono.empty())).verifyComplete();
            verifyNoInteractions(adminOperationLogService);
        }

        @Test
        @DisplayName("以 POST 实现的只读查询不记审计")
        void skipsReadOnlyPost() {
            StepVerifier.create(filter(false).filter(exchange(HttpMethod.POST, "/admin/provider-config/list"),
                    ex -> Mono.empty())).verifyComplete();
            StepVerifier.create(filter(false).filter(exchange(HttpMethod.POST, "/admin/provider-config/test-connection/1"),
                    ex -> Mono.empty())).verifyComplete();
            verifyNoInteractions(adminOperationLogService);
        }

        @Test
        @DisplayName("Playground 试聊不记审计")
        void skipsPlaygroundChat() {
            StepVerifier.create(filter(false).filter(exchange(HttpMethod.POST, "/admin/playground/stream"),
                    ex -> Mono.empty())).verifyComplete();
            StepVerifier.create(filter(false).filter(exchange(HttpMethod.POST, "/admin/playground/chat"),
                    ex -> Mono.empty())).verifyComplete();
            verifyNoInteractions(adminOperationLogService);
        }
    }

    @Nested
    class Write {

        @Test
        @DisplayName("认证管理员 + 控制器补充信息一起落库，X-Forwarded-For 未受信任时忽略")
        void recordsAdminAndEnrichment() {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                    .method(HttpMethod.POST, "/admin/provider-config/delete/5")
                    .header("X-Forwarded-For", "203.0.113.9")
                    .remoteAddress(new InetSocketAddress("192.168.1.10", 40000))
                    .build());
            exchange.getResponse().setStatusCode(HttpStatus.OK);

            Mono<Void> chain = filter(false).filter(exchange, ex -> {
                AdminAuditHolder.describe(ex, "PROVIDER", "5", "demo");
                AdminAuditHolder.summarize(ex, "级联删除：路由规则 3 条");
                return Mono.empty();
            });

            StepVerifier.create(chain.contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                            new TestingAuthenticationToken("alice", "pw", "ROLE_ADMIN"))))
                    .verifyComplete();

            ArgumentCaptor<AdminOperationLogDO> captor = ArgumentCaptor.forClass(AdminOperationLogDO.class);
            verify(adminOperationLogService, timeout(2000)).recordAsync(captor.capture());
            AdminOperationLogDO record = captor.getValue();
            assertThat(record.getAdminUsername()).isEqualTo("alice");
            assertThat(record.getAction()).isEqualTo("PROVIDER-CONFIG_DELETE");
            assertThat(record.getTargetType()).isEqualTo("PROVIDER");
            assertThat(record.getTargetId()).isEqualTo("5");
            assertThat(record.getTargetName()).isEqualTo("demo");
            assertThat(record.getSummary()).isEqualTo("级联删除：路由规则 3 条");
            assertThat(record.getClientIp()).isEqualTo("192.168.1.10");
            assertThat(record.getStatusCode()).isEqualTo(200);
            assertThat(record.getSuccess()).isTrue();
            assertThat(record.getErrorMessage()).isNull();
        }

        @Test
        @DisplayName("信任反向代理时取 X-Forwarded-For 首个地址")
        void usesForwardedForWhenTrusted() {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                    .method(HttpMethod.POST, "/admin/provider-config/toggle")
                    .header("X-Forwarded-For", "203.0.113.9, 10.0.0.1")
                    .remoteAddress(new InetSocketAddress("192.168.1.10", 40000))
                    .build());
            exchange.getResponse().setStatusCode(HttpStatus.OK);

            StepVerifier.create(filter(true).filter(exchange, ex -> Mono.empty())).verifyComplete();

            ArgumentCaptor<AdminOperationLogDO> captor = ArgumentCaptor.forClass(AdminOperationLogDO.class);
            verify(adminOperationLogService, timeout(2000)).recordAsync(captor.capture());
            assertThat(captor.getValue().getClientIp()).isEqualTo("203.0.113.9");
            assertThat(captor.getValue().getAdminUsername()).isEqualTo("anonymous");
        }

        @Test
        @DisplayName("下游抛错时记录失败与错误信息")
        void recordsFailure() {
            MockServerWebExchange exchange = exchange(HttpMethod.POST, "/admin/provider-config/add");
            exchange.getResponse().setStatusCode(HttpStatus.INTERNAL_SERVER_ERROR);

            StepVerifier.create(filter(false).filter(exchange, ex -> Mono.error(new IllegalStateException("boom"))))
                    .expectErrorMessage("boom").verify();

            ArgumentCaptor<AdminOperationLogDO> captor = ArgumentCaptor.forClass(AdminOperationLogDO.class);
            verify(adminOperationLogService, timeout(2000)).recordAsync(captor.capture());
            assertThat(captor.getValue().getSuccess()).isFalse();
            assertThat(captor.getValue().getErrorMessage()).isEqualTo("boom");
            assertThat(captor.getValue().getStatusCode()).isEqualTo(500);
        }

        @Test
        @DisplayName("路径末尾 ID 在控制器未补充时作为 targetId")
        void usesTrailingIdAsFallback() {
            MockServerWebExchange exchange = exchange(HttpMethod.POST, "/admin/api-key-config/delete/42");
            exchange.getResponse().setStatusCode(HttpStatus.OK);

            StepVerifier.create(filter(false).filter(exchange, ex -> Mono.empty())).verifyComplete();

            ArgumentCaptor<AdminOperationLogDO> captor = ArgumentCaptor.forClass(AdminOperationLogDO.class);
            verify(adminOperationLogService, timeout(2000)).recordAsync(captor.capture());
            assertThat(captor.getValue().getTargetId()).isEqualTo("42");
            assertThat(captor.getValue().getAction()).isEqualTo("API-KEY-CONFIG_DELETE");
        }
    }
}
