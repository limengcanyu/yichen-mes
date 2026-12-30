package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 成本缺口台账的一行（M107 领料缺口 / M109 退料偏差）。
 * 口径见 docs/material-cost-gap-design.md §3 与 docs/return-cost-gap-design.md §3。
 */
@Data
public class CostGapRow {

    private Long lineId;

    /** 领料单号（MB/MR） */
    private String issueDocNo;

    private String workOrderDocNo;

    private Integer lineNo;

    private Long materialId;

    /** 领料行上的冗余编码（V12 就有），不 join md_material */
    private String materialCode;

    private BigDecimal issueQty;

    private BigDecimal returnedQty;

    /** 待补：正常恒 0 */
    private BigDecimal issuedCostAmount;

    private LocalDateTime issueTime;

    /**
     * 缺口类型（M109）：{@code ISSUE} = 领料没成本；{@code RETURN} = 退料成本写偏（含写了但金额不对）。
     * 两型互斥（靠 issued_cost_amount 是否 > 0 区分），前端用它决定展示与可用动作。
     */
    private String gapType;

    /** 已回写的退料成本（M109，只有 RETURN 行有意义） */
    private BigDecimal returnedCostAmount;

    /** 应回写的退料成本 = 原领料单价 × 累计退量（M109，ISSUE 行为 null） */
    private BigDecimal expectedReturnedCost;

    /** 事件状态，由 service 回填：SENT / PENDING / DEAD / NONE */
    private String eventState;

    /**
     * 缺口原因（M124）：{@code EVENT_FAILED} = 事件没投成功（ERP 压根没收到，处置是重推）；
     * {@code COST_MISSING} = 事件已成功但金额仍为 0（处置是「一键补齐」按单号回填）；
     * {@code LEGACY_NO_LINE_COST} = 事件成功、缺口来自 M121 前「退货回执没有行成本」的历史单（只展示）。
     * 由 service 回填，前端据此决定按钮可用性——三种原因的动作完全不同，混成一条会让人点错。
     */
    private String gapReason;

    /** 委外单号（M124）：非空即委外发料，补齐走「按委外单 + external_no 匹配」通道 */
    private String subcontractNo;

    /**
     * 该单号「最差那条事件」的失败原因（M108）：重推后仍失败时，用户靠它判断该补库存还是改主数据。
     * 无事件或从未失败时为空。
     */
    private String eventError;
}
