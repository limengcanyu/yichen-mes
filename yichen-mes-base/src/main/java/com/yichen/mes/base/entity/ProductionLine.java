package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 产线
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_production_line")
public class ProductionLine extends BaseEntity {
    private Long workshopId;
    private String code;
    private String name;
    /** 基准产能（件/小时） */
    private BigDecimal capacityPerHour;
}
