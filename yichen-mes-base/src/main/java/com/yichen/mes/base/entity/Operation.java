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
}
