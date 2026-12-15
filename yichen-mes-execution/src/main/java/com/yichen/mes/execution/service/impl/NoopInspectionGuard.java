package com.yichen.mes.execution.service.impl;

import com.yichen.mes.execution.service.OperationInspectionGuard;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/** 默认检验守卫：未加载质量模块时放行（execution 独立运行） */
@Component
@ConditionalOnMissingBean(OperationInspectionGuard.class)
public class NoopInspectionGuard implements OperationInspectionGuard {

    @Override
    public void assertInspectionPassed(Long operationTaskId, boolean inspectionRequired) {
        // 无质量模块时放行
    }
}
