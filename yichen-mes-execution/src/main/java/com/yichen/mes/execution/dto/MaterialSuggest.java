package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 工单的按 BOM 领料建议 */
@Data
public class MaterialSuggest {

    private Long workOrderId;

    private Long bomId;

    private String bomCode;

    private String bomVersion;

    private BigDecimal planQty;

    private BigDecimal baseQty;

    /** 无生效 BOM 时的提示语；正常为空 */
    private String message;

    private List<MaterialSuggestLine> lines = new ArrayList<>();
}
