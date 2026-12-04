package com.code.aigateway.admin.model.rsp;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Playground 非流式响应：网关编码后的 OpenAI 格式响应体 + 路由归因信息。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PlaygroundChatRsp {

    /** 网关返回的 OpenAI Chat Completions 响应（原样） */
    private Object response;

    private PlaygroundMetaRsp meta;
}
