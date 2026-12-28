package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 物料主数据缓存：ERP base_material 的只读快照。
 *
 * ERP 是唯一权威，MES 只做展示、下拉选择与业务校验，绝不本地新增/修改。
 * 业务单据一律引用 erpMaterialId（不是本地 id），跨系统对账才对得上。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("md_material")
public class Material extends BaseEntity {

    /** ERP 物料主键（base_material.id） */
    private Long erpMaterialId;

    private String code;

    private String name;

    private String category;

    private String unit;

    private String spec;

    private BigDecimal purchasePrice;

    private BigDecimal salePrice;

    /**
     * 安全库存（ERP {@code base_material.safety_stock} 的同步镜像，M24-D）。
     *
     * <p>MRP 净需求按「毛需求 + 安全库存 − 供给」计算；同步有延迟，读到的是上次同步的快照。
     */
    private BigDecimal safetyStock;

    /**
     * 采购提前期天数（ERP {@code base_material.lead_time_days} 的同步镜像，M24-G）。
     *
     * <p><b>0 或 null = 未维护</b>（ERP 侧字段注释即如此），不是「当天到货」——
     * MRP 只对 {@code > 0} 的值推算建议下单日，0 会被显示成「—」而不是今天。
     */
    private Integer leadTimeDays;

    /**
     * 追踪方式（ERP {@code base_material.tracking} 的同步镜像，M66）：NONE / LOT / SERIAL。
     *
     * <p>只用来决定「完工时要不要逐台填序列号」；镜像可能滞后（物料刚在 ERP 改成 SERIAL、
     * MES 还没同步），此时 MES 放行、由 ERP 最终裁决——不为一个字段做穿透调用。
     */
    private String tracking;

    /**
     * 最小起订量（ERP {@code base_material.min_order_qty} 的同步镜像，M115，对标 SAP MARC-MINBM）。
     *
     * <p><b>0 = 不设下限</b>；MRP 的建议下单量 = max(向上取整到整箱倍数, 本值)，只对采购件生效。
     */
    private BigDecimal minOrderQty;

    /**
     * 整箱倍数（ERP {@code base_material.order_multiple} 的同步镜像，M115，对标 SAP MARC-BSTRF）。
     *
     * <p><b>0 = 不取整</b>；取整发生在抬到 {@link #minOrderQty} <b>之前</b>——
     * 顺序反了会把「需求 37、起订 500、倍数 300」算成 600。
     */
    private BigDecimal orderMultiple;

    /**
     * 最小生产量（ERP {@code base_material.min_production_qty} 的同步镜像，M117，对标 SAP MARC-MINLOS）。
     *
     * <p><b>0 = 不设下限</b>；MRP 自制件的建议开工量 = max(向上取整到生产舍入倍数, 本值)，只对自制件生效。
     */
    private BigDecimal minProductionQty;

    /**
     * 生产舍入倍数（ERP {@code base_material.production_rounding} 的同步镜像，M117，对标 SAP MARC-LOSFX）。
     *
     * <p><b>0 = 不取整</b>；取整发生在抬到 {@link #minProductionQty} <b>之前</b>——
     * 与采购侧的两参是两套独立字段：同一物料起订 500、生产最小 20 是正常配置，不复用。
     */
    private BigDecimal productionRounding;

    /** ERP 侧 updated_time，增量同步水位 */
    private LocalDateTime erpUpdatedTime;

    /** 写入 MES 的时间 */
    private LocalDateTime syncTime;
}
