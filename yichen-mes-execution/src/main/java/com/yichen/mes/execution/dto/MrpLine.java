package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * MRP 毛需求的一行（按物料合并）。
 *
 * <p>{@code minLevel} = 该物料在展开树上的最浅层级：0 = 直接来自销售订单的顶层物料，
 * 1 = 成品的一级组件，以此类推。同一物料出现在多条路径时只留至多 3 条代表路径，避免页面被撑爆。
 */
@Data
public class MrpLine {

    /** ERP 物料 id（= MES erpMaterialId） */
    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    /** 毛需求数量（已含各层损耗，逐层累乘） */
    private BigDecimal demandQty = BigDecimal.ZERO;

    /** 在展开树上的最浅层级（0 = 顶层） */
    private Integer minLevel;

    /** 需求日：取来源销售订单行的最早交期 */
    private LocalDate earliestDate;

    /** 来源销售订单号（去重，全部保留） */
    private List<String> orderNos = new ArrayList<>();

    /** 自制件的生效 BOM（BUY 行为空） */
    private Long bomId;

    /** 自制件的工艺路线（BOM 绑定优先） */
    private Long routingId;

    /** 代表性展开路径（至多 3 条） */
    private List<String> paths = new ArrayList<>();

    // ---------------- 净需求（M24-B） ----------------

    /** 现库存（ERP 跨仓汇总可用量）；null = 库存未知，不能当 0 */
    private BigDecimal stockQty;

    /** 采购在途（仅采购件有值；自制件恒为 null，不是 0） */
    private BigDecimal inTransitQty;

    /** 在制余量（仅自制件有值；只算已下达工单，plan − 完工 − 报废，下限 0） */
    private BigDecimal wipQty;

    /**
     * 已计划量（仅自制件有值；M24-C）：{@code CREATED / SCHEDULED} 工单的余量。
     *
     * <p>与 {@link #wipQty} 的状态集互斥（那边只算 {@code RELEASED / IN_PROGRESS / ON_HOLD}），
     * 语义对标 SAP 的「计划订单」与「生产订单」：都是已决定要做的量，成熟度不同。
     * 不加这一项，落单生成的草稿工单不进任何供给，净需求不会下降，人会反复落单。
     */
    private BigDecimal plannedQty;

    /**
     * 安全库存（M24-D，来自物料同步镜像，恒为数值，未设置为 0）。
     *
     * <p>它不是供给的一部分，而是<b>需求侧的加项</b>：{@code 净需求 = max(0, 毛需求 + 安全库存 − 供给)}。
     * 不设「未知」状态：物料没同步过来时 BOM 展不开，轮不到算这一项。
     */
    private BigDecimal safetyStockQty = BigDecimal.ZERO;

    /** 供给合计 = 库存 + 在途 / (在制 + 已计划)；null = 供给未知（不含安全库存） */
    private BigDecimal supplyQty;

    /** 净需求 = max(0, 毛需求 + 安全库存 − 供给)；null = 未知（未知不能显示成 0 或毛需求） */
    private BigDecimal netQty;

    /** 未知原因：STOCK（库存未知）/ IN_TRANSIT（在途未知）；null = 已知 */
    private String unknownReason;
}
