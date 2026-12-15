package com.yichen.mes.trace.adapter;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.trace.MaterialConsumePort;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.dto.RestoreRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.service.BatchService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 领料发料 → 批次台账的适配实现。
 * 物料匹配校验放在这里，因为只有追溯模块持有批次台账；execution 只依赖端口接口。
 */
@Component
@RequiredArgsConstructor
public class MaterialConsumePortImpl implements MaterialConsumePort {

    private final BatchService batchService;

    @Override
    public String consumeForIssue(Long batchId, Long materialId, java.math.BigDecimal qty,
                                  Long workOrderId, Long operationTaskId) {
        Batch batch = batchService.getById(batchId);
        if (batch == null) {
            throw new BusinessException(ErrorCode.BATCH_NOT_FOUND);
        }
        if (materialId == null || !materialId.equals(batch.getMaterialId())) {
            throw new BusinessException(ErrorCode.MATERIAL_BATCH_MISMATCH,
                    "批次 " + batch.getBatchNo() + " 不属于物料 " + materialId);
        }
        ConsumeRequest request = new ConsumeRequest();
        request.setBatchId(batchId);
        request.setQty(qty);
        request.setWorkOrderId(workOrderId);
        request.setOperationTaskId(operationTaskId);
        batchService.consume(request);
        return batch.getBatchNo();
    }

    @Override
    public String restoreForIssue(Long batchId, Long materialId, java.math.BigDecimal qty,
                                  Long workOrderId, Long operationTaskId, String reason) {
        Batch batch = batchService.getById(batchId);
        if (batch == null) {
            throw new BusinessException(ErrorCode.BATCH_NOT_FOUND);
        }
        if (materialId == null || !materialId.equals(batch.getMaterialId())) {
            throw new BusinessException(ErrorCode.MATERIAL_BATCH_MISMATCH,
                    "批次 " + batch.getBatchNo() + " 不属于物料 " + materialId);
        }
        RestoreRequest request = new RestoreRequest();
        request.setBatchId(batchId);
        request.setQty(qty);
        request.setWorkOrderId(workOrderId);
        request.setOperationTaskId(operationTaskId);
        request.setReason(reason);
        batchService.restore(request);
        return batch.getBatchNo();
    }
}
