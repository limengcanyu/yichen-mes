package com.yichen.mes.execution.trace;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.math.BigDecimal;

/** 批次分配结果：倒冲按 FEFO 挑批后的一段落库信息 */
@Data
@AllArgsConstructor
public class BatchAllocation {

    private Long batchId;

    private String batchNo;

    /** 从该批次扣减的数量 */
    private BigDecimal qty;
}
