package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 需求池列表行：实体 + 物料展示字段（从 md_material 一次 in 回填，不做 N+1） */
@Data
public class MrpDemandView {

    private Long id;

    private String docNo;

    private String demandType;

    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    private LocalDate demandDate;

    private BigDecimal quantity;

    private String status;

    private String remark;

    private String externalNo;
}
