package com.code.aigateway.admin.model.req;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 更新提供商配置请求对象
 *
 * <p>用于接收后台更新提供商配置时提交的参数。</p>
 * <p>其中 apiKey 为可选字段，传空字符串或 null 表示不更新密钥。</p>
 */
@Data
public class ProviderConfigUpdateReq {

    /** 主键 ID，用于定位要更新的提供商配置 */
    @NotNull(message = "ID 不能为空")
    private Long id;

    /** 乐观锁版本号，用于并发更新控制 */
    @NotNull(message = "版本号不能为空")
    private Long versionNo;

    /** 提供商编码，用于系统内唯一标识一个提供商实例 */
    @NotBlank(message = "提供商编码不能为空")
    private String providerCode;

    /** 提供商类型，例如 OPENAI、ANTHROPIC */
    @NotBlank(message = "提供商类型不能为空")
    private String providerType;

    /** 展示名称（可选，已与 providerCode 合并；未传时后端填为 providerCode） */
    private String displayName;

    /** 是否启用 */
    private Boolean enabled = true;

    /** 提供商基础地址，例如 OpenAI 兼容接口地址 */
    @NotBlank(message = "基础地址不能为空")
    private String baseUrl;

    /** Key 选择策略：ROUND_ROBIN / RANDOM / FALLBACK */
    @Pattern(regexp = "ROUND_ROBIN|RANDOM|FALLBACK", message = "Key 选择策略只能为 ROUND_ROBIN、RANDOM 或 FALLBACK")
    private String keySelectionStrategy;

    /** 认证方式：API_KEY=需要 API Key，NONE=无需 Key 即可调用（不携带认证头）；空值不更新 */
    @Pattern(regexp = "API_KEY|NONE", message = "认证方式只能为 API_KEY 或 NONE")
    private String authMode;

    /** 调用超时时间，单位秒，默认 60 秒 */
    private Integer timeoutSeconds = 60;

    /** 提供商优先级，数值越大优先级越高 */
    private Integer priority = 0;

    /**
     * 支持的下游协议列表。
     * <p>为空或 null 时表示支持所有协议。</p>
     */
    private List<String> supportedProtocols;

    /** 提供商级别自定义请求头（键值对），覆盖全局同名头 */
    private Map<String, String> customHeaders;

    /** thinking 参数兼容模式：full=完整官方参数（默认），simplified=仅输出 type 字段（适用于 MiMo 等第三方 API）；空值不更新 */
    @Pattern(regexp = "full|simplified", message = "thinking 兼容模式只能为 full 或 simplified")
    private String thinkingCompatMode;
    /**
     * 随提供商一并保存的 API Key 全量状态。
     * <p>为 null 时不改动 Key；非 null 时：带 id 的项更新，不带 id 的项新增，库中存在但未出现的 Key 被删除。</p>
     */
    @Size(max = 50, message = "单次最多提交 50 个 API Key")
    @Valid
    private List<ProviderApiKeyItemReq> apiKeys;
}
