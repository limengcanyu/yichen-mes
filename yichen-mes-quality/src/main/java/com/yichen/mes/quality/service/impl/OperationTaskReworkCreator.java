package com.yichen.mes.quality.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.mapper.OperationTaskMapper;
import com.yichen.mes.quality.entity.InspectionOrder;
import com.yichen.mes.quality.entity.Ncr;
import com.yichen.mes.quality.mapper.InspectionOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 返工任务创建器：NCR 处置为 REWORK 且关闭时，复制原工序任务生成返工任务。
 * 返工任务 seq = 原工单最大 seq + 10，确保顺序守卫不误判；状态 PENDING，走正常派工流程。
 */
@Component
@RequiredArgsConstructor
public class OperationTaskReworkCreator {

    private final InspectionOrderMapper inspectionMapper;
    private final OperationTaskMapper taskMapper;

    public Long createReworkTask(Ncr ncr) {
        InspectionOrder inspection = inspectionMapper.selectById(ncr.getInspectionOrderId());
        if (inspection == null || inspection.getOperationTaskId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "NCR 未关联可返工的工序任务");
        }
        OperationTask original = taskMapper.selectById(inspection.getOperationTaskId());
        if (original == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "原工序任务不存在，无法生成返工任务");
        }

        // 工单最大序号 + 10
        OperationTask last = taskMapper.selectList(Wrappers.<OperationTask>lambdaQuery()
                        .eq(OperationTask::getWorkOrderId, original.getWorkOrderId())
                        .orderByDesc(OperationTask::getSeq))
                .stream().findFirst().orElse(original);
        int reworkSeq = (last.getSeq() == null ? 0 : last.getSeq()) + 10;

        OperationTask rework = new OperationTask();
        rework.setWorkOrderId(original.getWorkOrderId());
        rework.setOperationId(original.getOperationId());
        rework.setSeq(reworkSeq);
        rework.setPlanQty(ncr.getQty() == null ? BigDecimal.ZERO : ncr.getQty());
        rework.setQualifiedQty(BigDecimal.ZERO);
        rework.setScrapQty(BigDecimal.ZERO);
        rework.setStatus("PENDING");
        rework.setRemark("NCR " + ncr.getDocNo() + " 返工任务");
        taskMapper.insert(rework);
        return rework.getId();
    }
}
