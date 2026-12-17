package com.yichen.mes.trace.adapter;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.trace.MaterialConsumePort;
import com.yichen.mes.execution.trace.BatchAllocation;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.dto.RestoreRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.service.BatchService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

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

    @Override
    public String scrapForIssue(Long batchId, Long materialId, java.math.BigDecimal qty,
                                Long workOrderId, Long operationTaskId, String reason) {
        Batch batch = mustMatch(batchId, materialId);
        batchService.scrap(batchId, qty, workOrderId, operationTaskId, reason);
        return batch.getBatchNo();
    }

    @Override
    public String reverseScrapForIssue(Long batchId, Long materialId, java.math.BigDecimal qty,
                                       Long workOrderId, Long operationTaskId, String reason) {
        Batch batch = mustMatch(batchId, materialId);
        batchService.reverseScrap(batchId, qty, workOrderId, operationTaskId, reason);
        return batch.getBatchNo();
    }

    private Batch mustMatch(Long batchId, Long materialId) {
        Batch batch = batchService.getById(batchId);
        if (batch == null) {
            throw new BusinessException(ErrorCode.BATCH_NOT_FOUND);
        }
        if (materialId == null || !materialId.equals(batch.getMaterialId())) {
            throw new BusinessException(ErrorCode.MATERIAL_BATCH_MISMATCH,
                    "批次 " + batch.getBatchNo() + " 不属于物料 " + materialId);
        }
        return batch;
    }

    @Override
    public List<BatchAllocation> allocate(Long materialId, BigDecimal qty) {        List<BatchAllocation> result = new ArrayList<>();
        if (materialId == null || qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
            return result;
        }
        List<Batch> candidates = batchService.list(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, materialId)
                .eq(Batch::getStatus, "AVAILABLE")
                .gt(Batch::getRemainingQty, BigDecimal.ZERO)
                .and(w -> w.isNull(Batch::getExpireDate).or().ge(Batch::getExpireDate, LocalDate.now())));
        // FEFO：先到期先出；无到期日排最后，同组内按先进先出（ID 递增近似入库顺序）
        candidates.sort(Comparator
                .comparing(Batch::getExpireDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Batch::getId));

        BigDecimal remaining = qty;
        for (Batch batch : candidates) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            BigDecimal take = batch.getRemainingQty().min(remaining);
            result.add(new BatchAllocation(batch.getId(), batch.getBatchNo(), take));
            remaining = remaining.subtract(take);
        }
        return result;
    }
}
