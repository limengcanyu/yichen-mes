package com.yichen.mes.quality.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/** 检验项记录：实测值 + 规格上下限 + 判定 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("qa_inspection_item")
public class InspectionItem extends BaseEntity {

    private Long inspectionOrderId;

    private String itemName;
    private String spec;
    private String measuredValue;
    @TableField("upper_value")
    private BigDecimal upper;

    @TableField("lower_value")
    private BigDecimal lower;
    private String unit;
    private String method;

    /** OK / NG / SKIP */
    private String judgement;
}
