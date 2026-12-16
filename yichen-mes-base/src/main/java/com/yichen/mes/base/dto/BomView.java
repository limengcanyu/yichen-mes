package com.yichen.mes.base.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** BOM 列表行：带产品编码/名称与行数 */
@Data
public class BomView {

    private Long id;

    private String code;

    private String name;

    private String bomVersion;

    private Long productMaterialId;

    private String productCode;

    private String productName;

    private BigDecimal baseQty;

    private String status;

    private Integer lineCount;

    private LocalDateTime updatedTime;
}
