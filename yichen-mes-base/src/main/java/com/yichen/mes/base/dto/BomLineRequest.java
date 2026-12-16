package com.yichen.mes.base.dto;

import lombok.Data;

import java.math.BigDecimal;

/** BOM 行入参 */
@Data
public class BomLineRequest {

    private Long componentMaterialId;

    private BigDecimal qtyPer;

    private BigDecimal lossRate;

    private Boolean isKey;

    private String remark;
}
