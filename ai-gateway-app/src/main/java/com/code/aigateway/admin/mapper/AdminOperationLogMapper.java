package com.code.aigateway.admin.mapper;

import com.code.aigateway.admin.model.dataobject.AdminOperationLogDO;
import com.code.aigateway.admin.model.req.AdminOperationLogQueryReq;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/** 管理后台操作审计日志 Mapper（插入为注解 SQL，分页查询在 XML 中） */
@Mapper
public interface AdminOperationLogMapper {

    @Insert("""
            INSERT INTO admin_operation_log (
                admin_username, method, path, action, target_type, target_id, target_name, summary,
                client_ip, status_code, success, error_message, duration_ms, create_time
            ) VALUES (
                #{adminUsername}, #{method}, #{path}, #{action}, #{targetType}, #{targetId}, #{targetName}, #{summary},
                #{clientIp}, #{statusCode}, #{success}, #{errorMessage}, #{durationMs}, #{createTime}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(AdminOperationLogDO record);

    /** 分页查询审计日志 */
    List<AdminOperationLogDO> selectPage(@Param("req") AdminOperationLogQueryReq req,
                                         @Param("offset") int offset, @Param("limit") int limit);

    /** 删除指定时间之前的记录（保留期清理） */
    int deleteBefore(@Param("before") LocalDateTime before);

    /** 统计分页总数 */
    long countPage(@Param("req") AdminOperationLogQueryReq req);
}
