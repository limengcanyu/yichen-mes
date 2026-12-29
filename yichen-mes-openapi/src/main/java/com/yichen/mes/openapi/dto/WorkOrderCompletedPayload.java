package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Outbox 主题 WO_COMPLETED 的载荷（由 execution 模块 WriteOutbox 写入）。
 * 字段与 WorkOrder 对应，新增字段需两处同步。
 */
@Data
public class WorkOrderCompletedPayload {

    private Long orderId;
    private String docNo;
    /** 产出物料 ID（引用 ERP 物料） */
    private Long productMaterialId;
    private String productBatchNo;
    /** 末工序合格数汇总 */
    private BigDecimal producedQty;

    /**
     * M120：该工单已由 ERP 委外收货入库的数量（末工序委外）。
     * <p>完工入库时 handler 按 {@code producedQty − subcontractReceivedQty} 入库；相等则跳过。
     * 单独带字段而不直接改 {@code producedQty}，是为了出问题时能看出「为什么这次入库数比产出数少」。</p>
     */
    private BigDecimal subcontractReceivedQty;
    private BigDecimal scrapQty;
    /** 成品质量结论：QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED */
    private String qualityStatus;
    /** 依据的检验单号，未检验为空 */
    private String inspectionNo;
    /** 实际完工日期（M17）：作为 ERP 批次的生产日期，与物料保质期一起推算失效日期 */
    private LocalDate completedDate;
    /**
     * 本工单材料成本净额（M22-A）：ERP 用它给成品入库定价（总额，由 ERP 除数量）。
     * costPending=true 时必须为空——半截金额比暂估更危险。
     */
    private BigDecimal materialCostAmount;
    /** 成本未归集（M22-A）：存在领料行成本还没从 ERP 回读，本次入库按 ERP 默认价暂估 */
    private Boolean costPending;

    /**
     * 本工单人工成本（M22-C-1）：Σ 报工工时 ÷ 60 × 工序费率，总额由 ERP 折成单价。
     * 为 0 时不上送（null）——传 0 会让 ERP 按「有人工但就是 0 元」处理。
     */
    private BigDecimal laborCostAmount;

    /** 本工单有效报工工时（分钟）：仅用于对账与展示，不参与定价 */
    private Integer laborMinutes;

    /**
     * 本工单制造费用（M22-C-2）：人工成本 × 附加率。
     * 附加率为 0 或没有人工基数时为 0，此时不上送（null）。
     */
    private BigDecimal overheadCostAmount;

    /**
     * 成品序列号（M66）：逗号分隔，个数 == producedQty（MES 侧已校验）。
     * 物料不按序列号管理时为 null（不是空串）。
     */
    private String serialNos;
}
