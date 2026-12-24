package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * ERP 开放平台库存写请求（与 yichen-erp StockWriteRequest 字段一一对应）。
 */
@Data
public class StockWriteRequest {

    /** 业务幂等键，符合 ERP 约束 ^[A-Za-z0-9_.:-]{4,128}$ */
    private String idempotencyKey;

    private Long materialId;

    private Long warehouseId;

    /** 批次号（M16，可空）：必须与 ERP 侧 StockWriteRequest 同名字段一致，否则 Jackson 静默丢弃 */
    private String batchNo;

    /**
     * 序列号清单（M66，可空）：逗号分隔，仅 tracking=SERIAL 的物料使用，个数必须等于 quantity。
     * 必须与 ERP 侧 StockWriteRequest 同名字段一致，否则 Jackson 静默丢弃（M16 batchNo 踩过同一个坑）。
     */
    private String serialNos;

    /** 供应商批号（M17，入库可空）：落到 ERP 批次档案 */
    private String supplierBatchNo;

    /** 生产日期（M17，入库可空）：与保质期一起决定失效日期 */
    private LocalDate productionDate;

    /** 失效日期（M17，入库可空）：决定 FEFO 顺序与过期后能否出库 */
    private LocalDate expiryDate;

    /** 保质期天数（M17，入库可空）：不传则 ERP 取物料主数据 */
    private Integer shelfLifeDays;

    /** 出库分配策略（M17，出库可空）：FIFO（默认）/ FEFO 先到期先出；入库忽略 */
    private String strategy;

    private BigDecimal quantity;

    private BigDecimal price;

    /** 生产订单材料成本净额（M22-A，入库可选，总额）：ERP 自己除数量算单价；与 price 同时传以 price 为准 */
    private BigDecimal materialCostAmount;

    /** 工单人工成本总额（M22-C-1，入库可选）：与 materialCostAmount 合计定价，字段名必须与 ERP 一一对应 */
    private BigDecimal laborCostAmount;

    /** 工单制造费用总额（M22-C-2，入库可选）：MES 侧按人工附加率算出，ERP 只入账不再分摊 */
    private BigDecimal overheadCostAmount;

    /**
     * 工单有效报工工时（分钟，M59-A 入库可选）：只落库供工单成本表展示与按工时分配用，不参与定价。
     * 少了它 ERP 侧的分项结构就是「有金额没工时」，工单成本表里这一列永远是「-」。
     */
    private Integer laborMinutes;

    /** 外部业务单号（工单号），写入 ERP 库存流水 biz_no */
    private String externalNo;

    /** 本次入库冲销的原出库业务单号（ERP 按它的出库单价入账）；出库接口忽略 */
    private String sourceBizNo;

    /** 质量结论（入库用）：QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED */
    private String qualityStatus;

    /** 来源检验单号（入库用） */
    private String inspectionNo;

    private String remark;
}
