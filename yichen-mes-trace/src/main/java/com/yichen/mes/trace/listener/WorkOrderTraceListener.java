package com.yichen.mes.trace.listener;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.execution.event.WorkOrderCompletedEvent;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.entity.GenealogyEdge;
import com.yichen.mes.trace.mapper.GenealogyEdgeMapper;
import com.yichen.mes.trace.service.BatchService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * 工单完工 → 批次追溯联动（本地事务内，随工单完工事务一起提交/回滚）。
 * 1) 创建成品批次（PRODUCT）
 * 2) 将该工单所有投料消耗边（output_batch_id 为空）闭合到成品批次 → 形成完整 DAG
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkOrderTraceListener {

    private final BatchService batchService;
    private final GenealogyEdgeMapper edgeMapper;

    @EventListener
    @Transactional(rollbackFor = Exception.class)
    public void onWorkOrderCompleted(WorkOrderCompletedEvent event) {
        // 1) 创建成品批次
        Batch product = batchService.produce(
                event.getProductMaterialCode(),
                event.getProducedQty() == null ? BigDecimal.ZERO : event.getProducedQty(),
                event.getWorkOrderId(),
                null // 谱系边在下方批量闭合，避免重复
        );

        // 2) 闭合该工单所有未指向产出批次的谱系边（投料消耗边）
        GenealogyEdge update = new GenealogyEdge();
        update.setOutputBatchId(product.getId());
        edgeMapper.update(update, Wrappers.<GenealogyEdge>lambdaUpdate()
                .eq(GenealogyEdge::getWorkOrderId, event.getWorkOrderId())
                .isNull(GenealogyEdge::getOutputBatchId));

        log.info("工单完工谱系生成: order={}, productBatch={}", event.getDocNo(), product.getBatchNo());
    }
}
