package com.yichen.mes.execution.event;

import lombok.Getter;
import org.springframework.context.ApplicationEvent;

import java.math.BigDecimal;

/**
 * 工单完工事件：由 execution 模块发布，trace 模块监听生成成品批次与谱系链。
 * 用 Spring 事件解耦，避免 execution → trace 的模块循环依赖（trace 已依赖 execution）。
 */
@Getter
public class WorkOrderCompletedEvent extends ApplicationEvent {

    private final Long workOrderId;
    private final String docNo;
    private final String productMaterialCode;
    private final String productBatchNo;
    private final BigDecimal producedQty;

    public WorkOrderCompletedEvent(Object source, Long workOrderId, String docNo,
                                   String productMaterialCode, String productBatchNo, BigDecimal producedQty) {
        super(source);
        this.workOrderId = workOrderId;
        this.docNo = docNo;
        this.productMaterialCode = productMaterialCode;
        this.productBatchNo = productBatchNo;
        this.producedQty = producedQty;
    }
}
