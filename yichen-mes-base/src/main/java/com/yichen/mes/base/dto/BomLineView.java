package com.yichen.mes.base.dto;

import lombok.Data;

import java.math.BigDecimal;

/** BOM 行视图：带组件编码/名称/单位，前端不用再查物料 */
@Data
public class BomLineView {

    private Long id;

    private Integer lineNo;

    private Long componentMaterialId;

    private String materialCode;

    private String materialName;

    private String unit;

    private BigDecimal qtyPer;

    private BigDecimal lossRate;

    private Boolean isKey;

    private Boolean backflush;

    /** 投入工序序号；空 = 末工序 */
    private Integer operationSeq;

    /** 投入工序名称（页面直接显示，不用二次查路线） */
    private String operationName;

    private String status;

    private String remark;
}
