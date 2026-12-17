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
    private BigDecimal scrapQty;
    /** 成品质量结论：QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED */
    private String qualityStatus;
    /** 依据的检验单号，未检验为空 */
    private String inspectionNo;
    /** 实际完工日期（M17）：作为 ERP 批次的生产日期，与物料保质期一起推算失效日期 */
    private LocalDate completedDate;
}
