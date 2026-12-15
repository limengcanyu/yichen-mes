package com.yichen.mes.quality.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/** 检验计划：定义检验类型、抽样规则（JSON）、适用物料/工序 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("qa_inspection_plan")
public class InspectionPlan extends BaseEntity {

    private String code;
    private String name;

    /** FIRST / PATROL / FINAL / INCOMING / OUTGOING */
    private String inspectionType;

    private Long materialId;
    private Long operationId;

    /** 抽样规则 JSON（全检 / 抽样数 / AQL） */
    private String sampleRule;
}
