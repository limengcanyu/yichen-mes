package com.yichen.mes.trace.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.statemachine.States;
import com.yichen.mes.trace.dto.BatchCreateRequest;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.dto.RestoreRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.entity.GenealogyEdge;
import com.yichen.mes.trace.mapper.BatchMapper;
import com.yichen.mes.trace.mapper.GenealogyEdgeMapper;
import com.yichen.mes.trace.service.BatchService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** 批次台账服务实现 */
@Service
@RequiredArgsConstructor
public class BatchServiceImpl extends ServiceImpl<BatchMapper, Batch> implements BatchService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private final GenealogyEdgeMapper edgeMapper;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Batch create(BatchCreateRequest request) {
        if (request.getQty() == null || request.getQty().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "批次数量必须大于 0");
        }
        if (request.getBatchType() == null || request.getBatchType().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "批次类型必填");
        }
        Batch batch = new Batch();
        batch.setMaterialId(request.getMaterialId());
        batch.setMaterialCode(request.getMaterialCode());
        batch.setBatchType(request.getBatchType());
        batch.setQty(request.getQty());
        batch.setRemainingQty(request.getQty());
        batch.setSupplierId(request.getSupplierId());
        batch.setSourceOrderNo(request.getSourceOrderNo());
        batch.setWorkOrderId(request.getWorkOrderId());
        batch.setExpireDate(request.getExpireDate());
        batch.setStatus("AVAILABLE");
        batch.setBatchNo(nextBatchNo(request.getMaterialCode()));
        save(batch);
        return batch;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void lock(Long id) {
        Batch batch = mustGet(id);
        States.assertTransition(States.BATCH, "批次", batch.getStatus(), "LOCKED");
        if (batch.getRemainingQty().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.BATCH_QTY_ERROR, "批次剩余数量为 0，不可锁定");
        }
        batch.setStatus("LOCKED");
        updateById(batch);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void unlock(Long id) {
        Batch batch = mustGet(id);
        States.assertTransition(States.BATCH, "批次", batch.getStatus(), "AVAILABLE");
        batch.setStatus("AVAILABLE");
        updateById(batch);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void expire(Long id) {
        Batch batch = mustGet(id);
        States.assertTransition(States.BATCH, "批次", batch.getStatus(), "EXPIRED");
        batch.setStatus("EXPIRED");
        updateById(batch);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public GenealogyEdge consume(ConsumeRequest request) {
        Batch batch = mustGet(request.getBatchId());
        if ("CONSUMED".equals(batch.getStatus()) || "EXPIRED".equals(batch.getStatus())) {
            throw new BusinessException(ErrorCode.BATCH_STATUS_ERROR, "批次已消耗或过期，不可再投入生产");
        }
        if (request.getQty() == null || request.getQty().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "消耗数量必须大于 0");
        }
        if (batch.getRemainingQty().compareTo(request.getQty()) < 0) {
            // M112：ERP 镜像批次的余量只是「上次同步那一刻」的快照，真实可用量在 ERP。
            // 这里不拦，拦截交给 ERP 出库校验（不足则 30001，由 M111 降级兜底）。
            // 若 MES 也拦，就会出现「ERP 明明有货、MES 说不够」的双头校验冲突：
            // 同步是懒的，别人在 ERP 直接出库、幂等回放都不会更新镜像。
            if (!Batch.SOURCE_ERP.equals(batch.getSource())) {
                throw new BusinessException(ErrorCode.BATCH_QTY_ERROR, "批次剩余数量不足");
            }
        }
        // LOCKED 或 AVAILABLE 均可消耗（AVAILABLE 直接消耗时隐式锁定）
        batch.setRemainingQty(batch.getRemainingQty().subtract(request.getQty()));
        if (batch.getRemainingQty().compareTo(BigDecimal.ZERO) == 0) {
            States.assertTransition(States.BATCH, "批次", batch.getStatus(), "CONSUMED");
            batch.setStatus("CONSUMED");
        }
        updateById(batch);

        GenealogyEdge edge = newEdge(request.getBatchId(), null, request.getQty(),
                request.getWorkOrderId(), request.getOperationTaskId(), "CONSUME");
        edgeMapper.insert(edge);
        return edge;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public GenealogyEdge restore(RestoreRequest request) {
        Batch batch = mustGet(request.getBatchId());
        if (request.getQty() == null || request.getQty().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "回补数量必须大于 0");
        }
        batch.setRemainingQty(batch.getRemainingQty().add(request.getQty()));
        if ("CONSUMED".equals(batch.getStatus())) {
            // 发空后又被红冲：数量回来了，状态必须跟着回来，否则批次永远不可再投料
            States.assertTransition(States.BATCH, "批次", batch.getStatus(), "AVAILABLE");
            batch.setStatus("AVAILABLE");
        }
        // EXPIRED 只回补数量不改状态：账面要一致，但过期料不能被红冲"洗白"复用
        updateById(batch);

        GenealogyEdge edge = newEdge(request.getBatchId(), null, request.getQty(),
                request.getWorkOrderId(), request.getOperationTaskId(), "RETURN");
        edge.setRemark(request.getReason());
        edgeMapper.insert(edge);
        return edge;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Batch produce(String materialCode, BigDecimal qty, Long workOrderId, List<Long> inputBatchIds) {
        BatchCreateRequest request = new BatchCreateRequest();
        request.setMaterialCode(materialCode);
        request.setBatchType("PRODUCT");
        request.setQty(qty);
        request.setWorkOrderId(workOrderId);
        request.setSourceOrderNo(workOrderId != null ? "WO-" + workOrderId : null);
        Batch product = create(request);

        if (inputBatchIds != null) {
            for (Long inputId : inputBatchIds) {
                Batch input = mustGet(inputId);
                // 谱系无环：产出批次不可能已存在于投入批次的上游（新批次无上游，天然无环）
                if (inputId.equals(product.getId())) {
                    throw new BusinessException(ErrorCode.BATCH_CYCLE);
                }
                GenealogyEdge edge = newEdge(inputId, product.getId(), qty, workOrderId, null, "PRODUCE");
                edgeMapper.insert(edge);
            }
        }
        return product;
    }

    @Override
    public Batch getByBatchNo(String batchNo) {
        return getOne(Wrappers.<Batch>lambdaQuery().eq(Batch::getBatchNo, batchNo), false);
    }

    /**
     * 报废标记（M20）：只落谱系边，**不动 remainingQty、不改状态**。
     * 料在发料那一刻已经从批次扣走，报废是车间这批料没了；再扣一次就是双扣，
     * 且批次扣到 0 会变 CONSUMED，扣不动等于「料废了却报不出废」。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public GenealogyEdge scrap(Long batchId, BigDecimal qty, Long workOrderId,
                               Long operationTaskId, String reason) {
        return writeScrapEdge("SCRAP", batchId, qty, workOrderId, operationTaskId, reason);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public GenealogyEdge reverseScrap(Long batchId, BigDecimal qty, Long workOrderId,
                                      Long operationTaskId, String reason) {
        return writeScrapEdge("SCRAP_REVERSE", batchId, qty, workOrderId, operationTaskId, reason);
    }

    private GenealogyEdge writeScrapEdge(String type, Long batchId, BigDecimal qty, Long workOrderId,
                                         Long operationTaskId, String reason) {
        mustGet(batchId);
        if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报废数量必须大于 0");
        }
        GenealogyEdge edge = newEdge(batchId, null, qty, workOrderId, operationTaskId, type);
        edge.setRemark(reason);
        edgeMapper.insert(edge);
        return edge;
    }

    private GenealogyEdge newEdge(Long inputId, Long outputId, BigDecimal qty,
                                  Long orderId, Long taskId, String type) {
        if (inputId == null && outputId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "谱系边至少需要投入或产出批次之一");
        }
        if (inputId != null && inputId.equals(outputId)) {
            throw new BusinessException(ErrorCode.BATCH_CYCLE);
        }
        GenealogyEdge edge = new GenealogyEdge();
        edge.setInputBatchId(inputId);
        edge.setOutputBatchId(outputId);
        edge.setWorkOrderId(orderId);
        edge.setOperationTaskId(taskId);
        edge.setQty(qty);
        edge.setEdgeType(type);
        edge.setOccurredAt(LocalDateTime.now());
        return edge;
    }

    private Batch mustGet(Long id) {
        Batch batch = getById(id);
        if (batch == null) {
            throw new BusinessException(ErrorCode.BATCH_NOT_FOUND);
        }
        return batch;
    }

    /** 批次号：<物料编码>-yyyyMMdd-序号（序号按当日该物料前缀计数） */
    private String nextBatchNo(String materialCode) {
        String prefix = (materialCode == null ? "MAT" : materialCode)
                + "-" + LocalDate.now().format(DATE) + "-";
        long count = count(Wrappers.<Batch>lambdaQuery().likeRight(Batch::getBatchNo, prefix));
        return prefix + String.format("%04d", count + 1);
    }
}
