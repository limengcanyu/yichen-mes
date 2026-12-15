package com.yichen.mes.trace.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 批次数量回补请求（领料红冲 / 退料） */
@Data
public class RestoreRequest {

    /** 回补的批次 ID */
    private Long batchId;

    /** 回补数量（>0） */
    private BigDecimal qty;

    /** 关联工单 */
    private Long workOrderId;

    /** 关联工序任务（可空） */
    private Long operationTaskId;

    /** 回补原因（写入谱系边备注） */
    private String reason;
}
