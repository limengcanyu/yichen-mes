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

    /** ERP 侧 updated_time，增量同步水位 */
    private LocalDateTime erpUpdatedTime;

    /** 写入 MES 的时间 */
    private LocalDateTime syncTime;
}
