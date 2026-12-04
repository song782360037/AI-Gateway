package com.code.aigateway.admin.service;

import com.code.aigateway.admin.model.req.ModelRedirectConfigAddReq;
import com.code.aigateway.admin.model.req.ModelRedirectConfigQueryReq;
import com.code.aigateway.admin.model.req.ModelRedirectConfigUpdateReq;
import com.code.aigateway.admin.model.rsp.ModelRedirectConfigRsp;
import com.code.aigateway.admin.model.rsp.ModelRedirectSyncResult;
import com.code.aigateway.common.result.PageResult;

import java.util.List;

/**
 * 模型重定向配置管理服务接口
 */
public interface IModelRedirectConfigService {

    /**
     * 新增模型重定向配置
     */
    Long add(ModelRedirectConfigAddReq req);

    /**
     * 更新模型重定向配置
     */
    void update(ModelRedirectConfigUpdateReq req);

    /**
     * 删除模型重定向配置
     */
    void delete(Long id);

    /**
     * 查询模型重定向配置详情
     */
    ModelRedirectConfigRsp getById(Long id);

    /**
     * 分页查询模型重定向配置
     */
    PageResult<ModelRedirectConfigRsp> list(ModelRedirectConfigQueryReq req);

    /**
     * 切换路由规则启用/禁用状态
     */
    void toggle(Long id, Long versionNo);

    /**
     * 查询去重后的对外模型名称列表（跨 Provider 去重）
     */
    List<String> listDistinctAliasNames();

    /**
     * 一键精确配置：为上游每个模型创建「别名 = 模型名」的精确匹配规则。
     *
     * <p>该提供商下已有同别名精确规则（任意目标模型）的跳过。</p>
     *
     * @param providerCode 目标提供商编码
     * @param models       上游模型标识列表
     * @return 同步结果（新建 / 跳过数量）
     */
    ModelRedirectSyncResult syncExactRules(String providerCode, List<String> models);
}
