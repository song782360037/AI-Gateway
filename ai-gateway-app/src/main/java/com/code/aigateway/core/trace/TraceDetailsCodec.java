package com.code.aigateway.core.trace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * TraceDetails 落库 JSON 的统一编解码入口。
 * <p>
 * TraceDetails 只含字符串/数值/布尔/列表等基础类型，不依赖 Spring 定制的 ObjectMapper；
 * 候选尝试记录器与统计采集器的兜底序列化共用同一实例，避免两份拷贝配置漂移。
 * </p>
 */
public final class TraceDetailsCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TraceDetailsCodec() {}

    /** 序列化为可落库的 JSON（调用方应传入 {@link TraceDetails#toLogSnapshot()} 的快照） */
    public static String toJson(TraceDetails details) throws JsonProcessingException {
        return MAPPER.writeValueAsString(details);
    }
}
