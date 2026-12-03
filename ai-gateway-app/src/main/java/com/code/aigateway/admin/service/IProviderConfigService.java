package com.code.aigateway.admin.service;

import com.code.aigateway.admin.model.req.ProviderConfigAddReq;
import com.code.aigateway.admin.model.req.ProviderConfigQueryReq;
import com.code.aigateway.admin.model.req.ProviderConfigUpdateReq;
import com.code.aigateway.admin.model.rsp.ProviderConfigRsp;
import com.code.aigateway.common.result.PageResult;

import java.util.List;

/**
 * 提供商配置管理服务接口
 */
public interface IProviderConfigService {

    /**
     * 新增提供商配置
     */
    Long add(ProviderConfigAddReq req);

    /**
     * 更新提供商配置
     */
    void update(ProviderConfigUpdateReq req);

    /**
     * 物理删除提供商配置及其全部 API Key。
     *
     * @param id            提供商配置主键
     * @param cascadeRoutes 为 true 时一并物理删除引用该提供商的路由规则与 Auto 路由候选；
     *                      为 false 时若存在引用则抛出 CONFIG_CONFLICT
     */
    /**
     * 物理删除提供商（含其全部 API Key），可选择级联删除引用它的路由规则与 Auto 路由候选。
     *
     * @return 删除结果，含 providerCode 与各级联删除数量，供审计日志使用
     */
    ProviderDeleteResult delete(Long id, boolean cascadeRoutes);

    /** 提供商删除结果 */
    record ProviderDeleteResult(String providerCode, int apiKeys, int redirectRules, int autoRouteCandidates) {
    }

    /**
     * 切换提供商配置启用/禁用状态
     */
    void toggle(Long id, Long versionNo);

    /**
     * 查询提供商配置详情
     */
    ProviderConfigRsp getById(Long id);

    /**
     * 分页查询提供商配置
     */
    PageResult<ProviderConfigRsp> list(ProviderConfigQueryReq req);

    /**
     * 批量更新提供商优先级
     *
     * @param items 包含 id、versionNo、priority 的列表
     */
    void batchUpdatePriority(List<ProviderPriorityItem> items);

    /** 批量更新优先级的单项参数 */
    record ProviderPriorityItem(Long id, Long versionNo, Integer priority) {}
}
