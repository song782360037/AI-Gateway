package com.code.aigateway.admin.model.req;

import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 随提供商更新一并提交的 API Key 项
 *
 * <p>表示该提供商 Key 的期望全量状态：</p>
 * <ul>
 *   <li>带 id：已有 Key，更新备注/启用/权重/排序（乐观锁，需携带 versionNo）</li>
 *   <li>不带 id：新增 Key，必须提供明文 apiKey</li>
 *   <li>库中存在但未出现在列表中的 Key 会被删除</li>
 * </ul>
 */
@Data
public class ProviderApiKeyItemReq {
    /** 主键 ID，为空表示新增 */
    private Long id;

    /** 乐观锁版本号，更新已有 Key 时必填 */
    private Long versionNo;

    /** API Key 明文，仅新增项使用（已有 Key 不支持改明文） */
    private String apiKey;

    /** 备注 */
    private String remark;

    /** 是否启用，默认启用 */
    private Boolean enabled;

    /** 权重（用于加权随机策略） */
    @Min(value = 1, message = "权重必须大于等于 1")
    private Integer weight;

    /** 排序号（用于 FALLBACK 策略） */
    @Min(value = 0, message = "排序号不能为负数")
    private Integer sortOrder;

    /** 是否为新增项（无 id 即新增） */
    public boolean isNew() {
        return id == null;
    }
}
