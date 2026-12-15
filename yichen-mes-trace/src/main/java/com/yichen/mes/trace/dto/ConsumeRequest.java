package com.yichen.mes.trace.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 投料消耗请求 */
@Data
public class ConsumeRequest {

    /** 消耗的来料批次 ID */
    private Long batchId;

    /** 消耗数量 */
    private BigDecimal qty;

    /** 关联工单 */
    private Long workOrderId;

    /** 关联工序任务（可空） */
    private Long operationTaskId;
}
