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
    /** 标准工时（分钟） */
    private BigDecimal stdMinutes;
    private Boolean isKeyOperation;
    private Boolean inspectionRequired;
    private Long inspectionPlanId;
    private String workInstruction;
}
