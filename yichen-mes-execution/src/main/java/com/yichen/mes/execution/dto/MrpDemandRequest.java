package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 需求池新建 / 改单请求（M25）。改单不允许改类型——单号前缀与类型绑定，改了就是另一张单。 */
@Data
public class MrpDemandRequest {

    /** 仅新建时有意义：FORECAST / INDEPENDENT */
    private String demandType;

    /** ERP 物料 id（= md_material.erp_material_id） */
    private Long materialId;

    private LocalDate demandDate;

    private BigDecimal quantity;

    private String remark;
}
