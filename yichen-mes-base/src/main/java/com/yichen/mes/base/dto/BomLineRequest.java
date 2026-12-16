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

    /** 是否倒冲（可空，按 false 处理） */
    private Boolean backflush;

    /** 投入工序序号（可空 = 末工序）；BOM 引用路线时必须是路线已存在的工序 */
    private Integer operationSeq;

    private String remark;
}
