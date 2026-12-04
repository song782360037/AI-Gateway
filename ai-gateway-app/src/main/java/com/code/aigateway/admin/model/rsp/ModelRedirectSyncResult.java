package com.code.aigateway.admin.model.rsp;

/**
 * 「一键精确配置」同步结果
 *
 * @param created 新建的精确规则数
 * @param skipped 因已存在同别名精确规则而跳过的模型数
 */
public record ModelRedirectSyncResult(int created, int skipped) {
    /** 参与同步的模型总数 */
    public int getTotal() {
        return created + skipped;
    }
}
