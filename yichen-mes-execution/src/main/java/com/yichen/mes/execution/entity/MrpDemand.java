package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * MRP 需求池（M25）：计划独立需求（预测）与独立需求，两者同表，靠 {@code demandType} 区分。
 *
 * <p><b>只有 ACTIVE 进 MRP</b>；销售订单对预测的冲销在每次计算时实时做，<b>不在本表落冲销结果</b>
 * ——落库要维护「冲销记录 + 解冲 + 预测改小守卫」三套状态，而每次 MRP 本来就要全量扫需求。
 *
 * <p>{@code materialId} 存 <b>ERP 物料 id</b>（与 BOM、工单同一口径），展示用的编码/名称从
 * {@code md_material} 回填，不在本表冗余。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("mrp_demand")
public class MrpDemand extends BaseEntity {

    public static final String TYPE_FORECAST = "FORECAST";

    public static final String TYPE_INDEPENDENT = "INDEPENDENT";

    public static final String STATUS_DRAFT = "DRAFT";

    public static final String STATUS_ACTIVE = "ACTIVE";

    public static final String STATUS_CANCELLED = "CANCELLED";

    /** FORECAST = 预测（会被销售订单冲销）/ INDEPENDENT = 独立需求（不冲销） */
    private String demandType;

    /** ERP 物料 id（= md_material.erp_material_id） */
    private Long materialId;

    private LocalDate demandDate;

    private BigDecimal quantity;

    /** 预留：SAP PIR 号等外部单号，未来对接用 */
    private String externalNo;
}
