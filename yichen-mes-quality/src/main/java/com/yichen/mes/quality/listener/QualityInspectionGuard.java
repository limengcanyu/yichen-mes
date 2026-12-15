package com.yichen.mes.quality.listener;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.service.OperationInspectionGuard;
import com.yichen.mes.quality.service.InspectionService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** 质量模块提供的检验守卫：必检工序必须有 CONFIRMED 且 PASS/CONCESSION 的检验单 */
@Primary
@Component
@RequiredArgsConstructor
public class QualityInspectionGuard implements OperationInspectionGuard {

    private final InspectionService inspectionService;

    @Override
    public void assertInspectionPassed(Long operationTaskId, boolean inspectionRequired) {
        if (inspectionRequired && !inspectionService.isPassedForTask(operationTaskId)) {
            throw new BusinessException(ErrorCode.INSPECTION_REQUIRED,
                    "关键工序检验未通过或尚未确认，不可完工");
        }
    }
}
