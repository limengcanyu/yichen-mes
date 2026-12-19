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
}
