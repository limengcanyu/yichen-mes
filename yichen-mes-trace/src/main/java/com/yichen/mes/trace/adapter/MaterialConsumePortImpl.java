package com.yichen.mes.trace.adapter;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.trace.MaterialConsumePort;
import com.yichen.mes.execution.trace.BatchAllocation;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.dto.RestoreRequest;
import com.yichen.mes.execution.trace.ErpBatchScope;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.service.BatchService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
@Slf4j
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
    public List<BatchAllocation> allocate(Long materialId, BigDecimal qty) {
        return allocate(materialId, qty, null);
    }

    /**
     * M123：按 ERP 批次范围选批。
     *
     * <p>本地台账里既有 {@code source=ERP} 的镜像行，也有 {@code source=MANUAL} 的自造行
     * （期初、手工建档、完工入库）。旧实现只看「本地还有量」，于是自造批号被选中 →
     * ERP 按批号精确扣桶报 30001 → M111 降级若总量也不够就 DEAD。
     *
     * <p>过滤只在「已查询」时生效：{@code QUERIED} 且有桶 → 只留 ERP 真桶里的批号；
     * {@code QUERIED} 但该物料零桶 → 不按批管理，本地照常分（上层会把 payload 批号置空）；
     * {@code UNKNOWN}（ERP 不可达）→ 退回老行为放行，同样由上层置空批号。
     *
     * <p>{@code VOID} 批次天然被排除：{@code status=AVAILABLE} 的条件已经挡掉了它。
     */
    @Override
    public List<BatchAllocation> allocate(Long materialId, BigDecimal qty, ErpBatchScope scope) {
        List<BatchAllocation> result = new ArrayList<>();
        if (materialId == null || qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
            return result;
        }
        List<Batch> candidates = batchService.list(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, materialId)
                .eq(Batch::getStatus, Batch.STATUS_AVAILABLE)
                .gt(Batch::getRemainingQty, BigDecimal.ZERO)
                .and(w -> w.isNull(Batch::getExpireDate).or().ge(Batch::getExpireDate, LocalDate.now())));
        if (scope != null && scope.isQueried() && !scope.noBucketOf(materialId)) {
            candidates.removeIf(batch -> !scope.containsBatchNo(materialId, batch.getBatchNo()));
            if (candidates.isEmpty()) {
                log.info("物料 {} 本地无可用的 ERP 真桶批次（ERP 有桶但本地未镜像/已耗完），本次不分配",
                        materialId);
            }
        }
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
