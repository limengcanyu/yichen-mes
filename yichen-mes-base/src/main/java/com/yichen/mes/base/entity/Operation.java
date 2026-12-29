package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 工序
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_operation")
public class Operation extends BaseEntity {
    private Long routingId;
    /** 工序序号（10, 20, 30…） */
    private Integer seq;
    private String code;
    private String name;
    /** 要求的工位类型 */
    private String stationType;
    /** 排程首选工位（APS），空 = 按 stationType 匹配 */
    private Long defaultStationId;
    /**
     * 归属车间（APS 资源池，M23-APS3C）：空 = 不限车间，全厂按 stationType 挑；
     * 非空时只在「该车间的工位」里挑（工位的车间由 station.lineId → base_production_line.workshopId 推导）。
     */
    private Long workshopId;
    /** 标准工时（分钟） */
    private BigDecimal stdMinutes;
    /**
     * 人工费率（元/小时，M22-C-1）。空 = 取全局 yichen.mes.cost.default-labor-rate；
     * 两处都为 0 时该工序的人工不计入成品成本（不建工作中心，费率直接挂工序）。
     */
    private BigDecimal laborRate;
    private Boolean isKeyOperation;
    private Boolean inspectionRequired;
    private Long inspectionPlanId;
    private String workInstruction;

    /** 是否委外加工（M118）：外协厂执行本工序，我方供料、付加工费 */
    private Boolean isOutsourced = Boolean.FALSE;
    /** 外协供应商 id（ERP base_supplier.id，MES 不落镜像） */
    private Long subcontractSupplierId;
    /** 外协供应商名称（冗余，仅展示） */
    private String subcontractSupplierName;
    /** 加工费单价（元/件，不含税），0 = 未定价（M118） */
    private java.math.BigDecimal subcontractPrice = java.math.BigDecimal.ZERO;
    /** 外协提前期（天），0 = 不按提前期提示（M118） */
    private Integer subcontractLeadDays = 0;
}
