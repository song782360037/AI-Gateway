package com.code.aigateway.admin.model.req;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 「一键精确配置」请求：拉取上游模型并为每个模型创建精确匹配路由规则
 */
@Data
public class ModelRedirectSyncExactReq {
    /** 目标提供商编码 */
    @NotBlank(message = "提供商编码不能为空")
    private String providerCode;
}
