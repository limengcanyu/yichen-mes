package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * ERP 完工入库分项完整性（M125 读口）。
 *
 * <p>为什么需要它：MES 的 {@code finished_cost_amount} 只有金额口径，「金额对了但 ERP 入库流水
 * 三列分项全空」用金额判不出来（真机 71 笔完工入库里 64 笔是这种形态）。补分项不动金额——
 * ERP 在「目标金额一致（SKIPPED）」分支同样回填三列，所以 MES 只需把带分项的重估请求发给它。
 */
@Data
public class ErpReceiptBreakdown {

    private String workOrderNo;

    /** 该工单完工入库流水行数（逐件/分批入库多行） */
    private long receiptCount;

    /** 未拆分项的行数（三列全 NULL） */
    private long unsplitCount;

    /** 未拆部分的成本金额 */
    private BigDecimal unsplitAmount;

    /** 该工单全部完工入库成本金额 */
    private BigDecimal receiptAmount;
}
