package com.yichen.mes.base.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** BOM 新建/修改入参：头 + 行一次性提交 */
@Data
public class BomCreateRequest {

    private String code;

    private String name;

    private String bomVersion;

    private Long productMaterialId;

    private BigDecimal baseQty;

    private Long routingId;

    private String remark;

    private List<BomLineRequest> items;
}
