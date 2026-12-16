package com.yichen.mes.framework.config;

import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;

import java.util.Set;

/**
 * MyBatis-Plus 多租户处理器：自动为所有业务表拼接 tenant_id 条件
 */
public class TenantLineHandlerImpl implements TenantLineHandler {

    /** 不参与租户隔离的全局表（新增全局表必须加入此清单） */
    private static final Set<String> IGNORE_TABLES = Set.of(
            "sys_tenant",
            "sys_permission",
            "sys_user_role",
            "sys_role_permission",
            "md_collector_device"
    );

    @Override
    public Expression getTenantId() {
        Long tenantId = TenantContext.getTenantId();
        return new LongValue(tenantId == null ? 0L : tenantId);
    }

    @Override
    public String getTenantIdColumn() {
        return "tenant_id";
    }

    @Override
    public boolean ignoreTable(String tableName) {
        return IGNORE_TABLES.contains(tableName);
    }
}
