# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 开发命令

- Java 21，Spring Boot 3.3.5，WebFlux（响应式）
- 构建（含前端）：`mvn clean package`
- 全量测试：`mvn test`（推荐，自动处理模块依赖顺序）
- 单测类：`mvn test -pl ai-gateway-app`（前提：SDK 已安装到本地仓库 `mvn install -pl ai-gateway-sdk -DskipTests`）
- 单测方法：`mvn -Dtest=ClassName#methodName -pl ai-gateway-app test`
- 本地启动：`mvn spring-boot:run -Plocal -pl ai-gateway-app`（使用 `application-local.yml`）
- 监控端点：`GET /actuator/health/liveness`（容器 healthcheck 用）、`GET /actuator/health/readiness`（含 DB/Redis 与上游探测）；仅 health/info 可匿名访问，`/actuator/prometheus` 等需要管理员会话
- 端到端协议矩阵测试：`scripts/e2e/matrix.py`（通过环境变量指定网关地址、API Key 与三种上游协议的模型别名，见文件头注释）
- 前端开发：进入 `ai-gateway-app/frontend-vue/` 后执行 `npm run dev`、`npm run build`、`npm run preview`
- SDK 测试：`mvn test -pl ai-gateway-sdk`
- SDK 安装到本地仓库：`mvn install -pl ai-gateway-sdk -DskipTests`（当 ai-gateway-app 单独测试找不到 SDK 类时执行）

## 核心架构

多协议 AI API 网关：接受 OpenAI / Anthropic / Gemini 等协议请求，统一内部模型处理，路由到后端 Provider，按原始协议格式返回。

### 多协议适配（策略模式）

```text
[请求协议] → ProtocolAdapter.parse() → UnifiedRequest
                                              ↓
                                         ChatGatewayService
                                         (parse→route→capability→provider call→encode)
                                              ↓
[响应协议] ← ProtocolAdapter.encode()  ← UnifiedResponse
```

| 协议 | 端点 | 流式格式 |
|------|------|---------|
| OpenAI Chat | `POST /v1/chat/completions` | SSE + `[DONE]` 终止符 |
| OpenAI Responses | `POST /v1/responses` | 命名 SSE 事件 |
| Anthropic Messages | `POST /v1/messages` | 命名 SSE（message_start, content_block_delta 等） |
| Gemini | `POST /v1beta/models/{model}:generateContent` | NDJSON（非 SSE） |

协议适配器分为两层：
- **SDK 层**（`ai-gateway-sdk/.../sdk/protocol/`）：`ProtocolAdapter.java` — 核心接口（parse/encode/buildError），依赖仅 Jackson + Lombok + SLF4J
- **App 层**（`ai-gateway-app/.../core/protocol/`）：`ProtocolAdapter.java` — Spring-aware 接口，返回 `Flux<ServerSentEvent<String>>`，通过 `AbstractSdkProtocolAdapter` 桥接 SDK 实例

关键文件：
- `ai-gateway-sdk/.../sdk/protocol/ProtocolAdapter.java` — SDK 核心接口
- `ai-gateway-sdk/.../sdk/protocol/AbstractProtocolAdapter.java` — SDK 共享基类
- `ai-gateway-app/.../core/protocol/ProtocolAdapter.java` — App 层 Spring-aware 接口
- `ai-gateway-app/.../core/protocol/AbstractSdkProtocolAdapter.java` — SDK ↔ App 桥接层（类型转换 + SSE 桥接）
- `ai-gateway-app/.../core/protocol/ProtocolResolver.java` — 从 URL 路径或 exchange 属性解析协议
- App 层四个实现：`OpenAiChatProtocolAdapter`、`OpenAiResponsesProtocolAdapter`、`AnthropicProtocolAdapter`、`GeminiProtocolAdapter`（均委托 SDK 对应类）
- `ai-gateway-sdk/.../sdk/model/UnifiedRequest.java` 等 — SDK 版协议无关模型
- `ai-gateway-sdk/.../sdk/model/ProtocolType.java` — 协议类型枚举（唯一定义，App 直接复用）

Controller 是薄层：注入对应 ProtocolAdapter，调用 ChatGatewayService，处理 SSE/NDJSON vs JSON 响应。

### 双层模型路由

1. **`PersistentModelRouter`**（`@Primary`）：从 `RoutingSnapshotHolder`（内存 `AtomicReference`）读取，数据来源于数据库。若快照为空或别名未找到，回退到 YAML。
2. **`ConfigBasedModelRouter`**（回退）：读取 `application.yml` 中 `gateway.modelAliases` + `gateway.providers`。
3. **智能路由**：`auto_route_config` + `auto_route_candidate` 维护候选模型和评分策略，默认策略为 `SMART_SCORE`。

运行时配置刷新流程：DB → 解密 API Key（AES-256-GCM）→ 构建 `RoutingConfigSnapshot` → 原子交换到 `RoutingSnapshotHolder` → 预热 Redis。

关键点：
- `provider_config.supported_protocols` 控制 Provider 支持的协议集合。
- `model_redirect_config.match_type` 支持 `EXACT` / `GLOB` / `REGEX`。
- `supported_model` 维护对外模型列表和前端模型支持配置。
- 路由排序主要由 Provider 优先级和运行时治理状态共同决定。

关键文件：`core/router/PersistentModelRouter.java`、`core/runtime/RoutingSnapshotHolder.java`、`admin/service/RuntimeConfigRefreshService.java`

### 双层鉴权

**Layer 1 — API Key 鉴权**（`ApiKeyAuthWebFilter`，拦截 `/v1/**` 和 `/v1beta/**`）：
- 从 `Authorization: Bearer` 或 `X-Api-Key` 提取 `ak-` 前缀密钥
- SHA-256 哈希后在 `api_key_config` 表中查找，校验状态、过期、每日额度、RPM、小时限额、累计额度
- 失败时返回**调用方协议格式的 401 错误**
- 开关：`gateway.auth.enabled`

**Layer 2 — Admin Session 鉴权**（`AdminSessionAuthWebFilter` + `AdminSecurityConfig`）：
- `/admin/login`、`/admin/logout`、`/admin/bootstrap/**` 处理登录、退出和首次初始化
- 其余 `/admin/**` 需要 HttpOnly Cookie 中的会话令牌
- 原始 session token 只保存在 Cookie 中，数据库 `admin_session.session_token_hash` 保存哈希
- 修改用户名/密码等敏感操作会轮换会话，并使其他设备会话失效
- 后台写操作通过 `AdminCsrfWebFilter` 做 CSRF Cookie/Header 校验

### 统计采集（异步非阻塞）

`RequestStatsContextFilter` → Controller 设置 requestInfo → `ChatGatewayService` 调用 `RequestStatsCollector.collectSuccess/collectError` → Reactor `Sinks.Many` 批量异步刷写，写入 `request_log` + 更新 `request_stat_hourly` 聚合表。`ModelPriceTable` 提供静态价格查找用于成本估算。

请求日志已包含响应协议、请求路径、API Key 前缀、候选数、尝试数、Failover 次数、重试次数、熔断跳过、限流触发、上游状态码、上游错误类型、终止阶段、缓存 Token 等治理与归因字段。

### Provider 客户端架构

`AbstractProviderClient` 提供共享基础设施：运行时配置解析、WebClient 构建、指数退避重试、流式重试（仅首个 token 前重试）、错误码映射（429→RATE_LIMIT, 5xx→SERVER_ERROR）。

四个实现：
- `OpenAiProviderClient` — POST `/v1/chat/completions`
- `OpenAiResponsesProviderClient` — POST `/v1/responses`
- `AnthropicProviderClient` — POST `/v1/messages`（x-api-key header, 6 事件 SSE 状态机）
- `GeminiProviderClient` — POST `/v1beta/models/{model}:generateContent`（x-goog-api-key header, NDJSON）

### Admin 管理后台

Vue 3 + TypeScript + Pinia + Element Plus 前端（`frontend-vue/`），Maven 构建时自动打包到 `static/frontend-vue`。

后端 Admin 接口统一使用 `R<T>` 包装响应（`{success, code, message, data}`）。

主要功能：
- 登录/初始化：`/admin/login`、`/admin/logout`、`/admin/bootstrap/status`、`/admin/bootstrap/setup`
- 仪表盘：请求量、Token、成本、RPM/TPM、模型排行、最近请求、缓存 Token
- Provider 配置管理：Provider CRUD、启用/禁用、连通性测试、排序、支持协议
  - 删除 Provider 是**物理删除**（`provider_config.provider_code` 上有 `(provider_code, deleted)` 唯一键，软删会让同名编码无法二次删除），默认级联物理删除其 API Key、`model_redirect_config` 关联规则和 `auto_route_candidate` 关联候选；接口参数 `cascadeRoutes=false` 时保留"有引用则拒绝"的旧保护
- 模型配置：智能路由、候选评分、模型支持管理
- API Key 管理：生成、状态、过期、每日额度、RPM、小时限额、累计额度
- 请求日志：链路追踪、重试/Failover/限流/错误详情
- 操作日志：管理员写操作审计（`AdminOperationLogFilter` 自动记录 `/admin` 下 POST/PUT/PATCH/DELETE；控制器通过 `AdminAuditHolder.describe/summarize` 补充对象与摘要；IP 仅在 `trust-forwarded-headers=true` 时读取 X-Forwarded-For）
- 运行时状态：快照版本、刷新来源、同步状态、手动刷新
- 账号操作：修改用户名、修改密码、退出登录

关键前端文件：
- `frontend-vue/src/router/index.ts` — 路由与登录守卫
- `frontend-vue/src/layout/ConsoleLayout.vue` — 管理后台布局与账号操作
- `frontend-vue/src/views/login/LoginView.vue` — 登录与初始化
- `frontend-vue/src/views/dashboard/DashboardView.vue` — 仪表盘
- `frontend-vue/src/views/provider/ProviderManagementView.vue` — Provider 管理
- `frontend-vue/src/views/model-config/ModelConfigView.vue` — 模型配置入口
- `frontend-vue/src/views/api-key/ApiKeyConfigView.vue` — API Key 管理
- `frontend-vue/src/views/log/RequestLogView.vue` — 请求日志
- `frontend-vue/src/views/log/OperationLogView.vue` — 操作审计日志
- `frontend-vue/src/views/runtime/RuntimeStatusView.vue` — 运行时状态

### 数据库

MySQL + Flyway 迁移，MyBatis Mapper。

| 迁移 | 说明 |
|------|------|
| V1 | `provider_config`、`model_redirect_config` |
| V2 | `request_log`、`request_stat_hourly` |
| V3-V4 | `api_key_config` 与 RPM/小时限流字段 |
| V5-V8 | 路由配置精简、Provider 支持协议、路由匹配类型 |
| V9-V11 | 缓存 Token、取消数、请求链路追踪与治理字段 |
| V12 | `admin_user`、`admin_session` |
| V13-V16 | `auto_route_config`、`auto_route_candidate` 与智能评分策略 |
| V17-V18 | `supported_model` 与唯一约束修正 |
| V26 | `admin_operation_log`（管理后台操作审计日志，默认保留 180 天） |
| V27 | `provider_config.auth_mode`（认证方式：`API_KEY` / `NONE`，无需 Key 的上游） |

Provider API Key 使用 AES-256-GCM 加密存储（`provider_config.api_key_ciphertext` + `api_key_iv`），密钥配置在 `gateway.security.api-key-secret`（docker profile 下必须设置且不能是内置默认值，否则启动失败）。

**无需 Key 的 Provider**（`auth_mode = NONE`，如本地 Ollama / 内网自建服务，带认证头反而被拒）：
- 必须显式标记；`API_KEY` 模式下无可用 Key 仍然跳过该 Provider，不要把"漏配 Key"当成"无需 Key"。
- 路由用占位条目 `ProviderKeyEntry.ANONYMOUS`（apiKey 为空串，日志中 Key 标识显示 `无需Key`），`providerKeyEntries` 为空列表，不做 Key 降级。
- `RouteResult.providerAuthMode` 经 `internalContext` 的 `GatewayMetadataKeys.PROVIDER_AUTH_MODE` 传给 Provider 客户端；`resolveRuntimeConfig` 仅在 `NONE` 时放行空 Key，各客户端的 `applyAuthHeader` 在 Key 为空时不发认证头。
- `NONE` 模式下已配置的 Key 不删除、不参与调用，且禁止新增 Key（后端校验 + 前端隐藏入口）。
- Provider 表单内的 API Key 区块是**内联全量编辑**：新增/编辑都随表单一次「保存」提交（`ProviderConfigAddReq.apiKeys` / `ProviderConfigUpdateReq.apiKeys`）。更新接口中 `apiKeys == null` 表示不改动；非 null 时带 id 更新、不带 id 新增、未提交的已有 Key 软删，API_KEY 模式下清空启用 Key 会被拒绝。单 Key 接口 `/admin/provider-api-key/*` 仍保留。
- 路由规则「一键精确配置」（`POST /admin/model-redirect-config/sync-exact`）：拉上游 `/v1/models`，为每个模型建 `别名 = 模型名` 的 EXACT 规则；该提供商下已有同别名精确规则（任意目标）的跳过。
- 路由规则（`model_redirect_config`）与 Provider API Key（`provider_api_key`）的**单条删除也是物理删除**（`ModelRedirectConfigMapper.deleteById` / `ProviderApiKeyMapper.deleteById`），与提供商删除口径一致；表上的 `deleted` 列仅为兼容存量软删行保留，查询仍带 `deleted = 0`。`supported_model`、`auto_route_*`、`api_key_config` 仍是逻辑删除。
- `loadTestContext*` 返回 null 时在响应式链里是**空 Mono**而不是错误，`flatMap` 不会执行；调用方需用 `Optional`/`switchIfEmpty` 显式转成错误，否则会返回 HTTP 200 空体。
- YAML 兜底路由（`gateway.providers`）不支持无 Key 模式。

### 跨协议转换约定（App 层 ProviderClient / SDK Adapter）

- 同协议直通：客户端协议与上游协议一致时走 `nativeHistory` 原样透传，不做任何改写；以下规则只作用于跨协议。
- 工具参数 JSON Schema 在发往 Anthropic/Gemini 前经 `ToolSchemaSanitizer` 清洗（合并根级 oneOf/anyOf、移除上游不支持的关键字），OpenAI 上游不处理。
- Anthropic thinking 签名 ↔ Responses `reasoning.encrypted_content` 使用 `ThinkingSignatureEnvelope`（`anthropic-v1:<kind>:<base64url>`）往返；OpenAI 自有的 encrypted_content 不解封，且只能路由到 Responses 上游。
- Responses 内置工具（`web_search`/`code_interpreter`）与 Anthropic `server_tool_use`/`*_tool_result` 块互相映射；Gemini 上游同理转换为 `googleSearch`。
- 拒绝内容：Responses `refusal` part 统一为带 `refusal=true` 标记的文本 part；Anthropic `refusal_stop` → `content_filter`。
- 跨协议请求中的 http(s) 图片 URL 发往 Gemini 前由 `RemoteImageInliner` 拉取内联（SSRF 防护：拒绝内网地址、限制跳转与大小），失败回退为 `fileUri`。
- `n > 1` 只能路由到 OpenAI Chat / Gemini 上游，其余候选由 `DefaultCapabilityChecker` 拒绝（CAPABILITY_NOT_SUPPORTED）。

## 修改时容易误判的点

- 新增协议或 Provider 时，通常需要同步修改：SDK 的 `ProtocolAdapter` 实现 + SDK 的 `ProtocolType` 枚举 + App 层的 `ProtocolAdapter` 实现（委托 SDK）+ Controller + Provider 客户端 + 路由配置 + Provider 支持协议。
- Unified* 模型只在 SDK 中定义（App 直接复用，不再有 App 版副本）；新增字段只需改 SDK。`UnifiedRequest.metadata` 只放客户端透传字段，网关内部数据（上游 Key 列表、统计上下文等）放 `internalContext`（`@JsonIgnore`，不会序列化进请求体/日志）。
- App 层的 `ErrorCode`（21个值）是 SDK `ErrorCode`（17个值）的超集。SDK 只定义协议转换所需最小集合（不含 CONFIG_* 等 Admin 专用错误码）。新增 App ErrorCode 时，若需映射到协议错误类型，同步在 SDK 添加对应枚举值。
- `ProtocolType` 在 SDK 中唯一定义，App 无独立协议枚举，直接复用。
- 流式输出逻辑在 `ChatGatewayService` 中，不是单纯靠 DTO 序列化；SSE/NDJSON 格式由 `ProtocolAdapter.encodeStreamEvent()` 和 `terminalStreamEvents()` 决定。
- 新增协议优先围绕 SDK 的 `sdk/model` 扩展，不要让 provider 专属 DTO 穿透到 controller/service 层。
- Gemini 协议使用 NDJSON 而非 SSE，其 ProtocolAdapter 的 `isSse()` 返回 false。
- Admin 鉴权当前是 HttpOnly Cookie + 数据库会话，不是 JWT；不要再引入本地 Token 存储。
- Admin 写接口要注意 CSRF Cookie/Header 机制，前端 API 调用需要保持凭据与 CSRF 头一致。
- 统计采集是异步的，`RequestStatsCollector` 使用 Reactor `Sinks`，不阻塞请求链路。
- 运行时路由配置通过 `RoutingSnapshotHolder` 的原子交换实现热更新，无需重启。
- `supported_model` 负责对外模型列表和前端模型支持，不应和 `model_redirect_config` 混淆。
- Auto Route 配置和传统模型重定向规则是两套数据结构，候选评分字段在 `auto_route_candidate`。
- `GatewayException` + `ErrorCode` 用于网关链路异常，`BizException` 用于 Admin 模块业务异常，两者的异常处理器分别处理。
- `GlobalExceptionHandler` 根据 `ProtocolResolver` 解析的协议，调用对应 `ProtocolAdapter.buildError()` 返回协议格式错误。
- 入站 DTO 继承 `api/request/ExtensibleRequest`：未声明的字段由 `@JsonAnySetter` 收集、`@JsonAnyGetter` 在 `convertValue` 时写回顶层，SDK 解析器直接读 Map。DTO 只声明统计/校验必需字段，**不要**改成 `Map`/`JsonNode` 直通，也不要移除 `ignoreUnknown`。
- `AbstractSdkProtocolAdapter.NATIVE_PASSTHROUGH_KEYS` 列出同协议时原样回放的顶层字段（messages/system/input/tools/generationConfig/text 等）；各 Provider 的 `preserveNativeHistory(...)` 只回放自己协议认识的部分，跨协议一律走统一模型重建。
- `unified.metadata` 是客户端 metadata 的**拷贝**，路由层会往里写网关内部对象；回放时必须从 `nativeHistory` 取原始值。
- 对 Anthropic 上游只在 `thinkingCompatMode=simplified` 时注入无签名 thinking 占位块；Gemini 3 上游对无签名的历史 functionCall 注入 `GeminiProviderClient.SKIP_THOUGHT_SIGNATURE`。
- 三个聊天 Provider 都有工具配对修复（孤儿 tool_result 丢弃、未应答 tool_call 补 is_error 占位结果），改消息构建逻辑时保持该行为。
