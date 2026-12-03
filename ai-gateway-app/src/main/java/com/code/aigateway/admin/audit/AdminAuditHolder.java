package com.code.aigateway.admin.audit;

import org.springframework.web.server.ServerWebExchange;

/**
 * 当前请求的审计补充信息载体。
 * <p>
 * {@link AdminOperationLogFilter} 在请求进入时把该载体放入 exchange attributes，
 * 控制器/服务层在处理过程中补充业务语义（对象名称、级联影响等），
 * 过滤器在请求结束时统一落库。补充失败不影响主流程。
 * </p>
 */
public final class AdminAuditHolder {

    /** exchange attribute key */
    public static final String ATTRIBUTE_KEY = AdminAuditHolder.class.getName() + ".ENTRY";

    private String targetType;
    private String targetId;
    private String targetName;
    private String summary;

    private AdminAuditHolder() {
    }

    /** 过滤器创建并放入 exchange */
    public static AdminAuditHolder createIn(ServerWebExchange exchange) {
        AdminAuditHolder holder = new AdminAuditHolder();
        exchange.getAttributes().put(ATTRIBUTE_KEY, holder);
        return holder;
    }

    /** 获取当前请求的载体；不在审计范围内（如 GET 请求）时为 null */
    public static AdminAuditHolder from(ServerWebExchange exchange) {
        Object value = exchange.getAttributes().get(ATTRIBUTE_KEY);
        return value instanceof AdminAuditHolder holder ? holder : null;
    }

    /** 补充业务对象信息，便于审计日志直接定位到具体配置 */
    public static void describe(ServerWebExchange exchange, String type, String id, String name) {
        AdminAuditHolder holder = from(exchange);
        if (holder == null) {
            return;
        }
        holder.targetType = type;
        holder.targetId = id;
        holder.targetName = name;
    }

    /** 补充业务摘要（如级联删除了几条规则） */
    public static void summarize(ServerWebExchange exchange, String summary) {
        AdminAuditHolder holder = from(exchange);
        if (holder != null) {
            holder.summary = summary;
        }
    }

    public String getTargetType() {
        return targetType;
    }

    public String getTargetId() {
        return targetId;
    }

    public String getTargetName() {
        return targetName;
    }

    public String getSummary() {
        return summary;
    }
}
