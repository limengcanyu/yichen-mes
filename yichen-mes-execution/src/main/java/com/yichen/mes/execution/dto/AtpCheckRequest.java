package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 交期承诺查询（M27）：一次最多 20 行，各行独立评估（不做批量内相互占量）。
 */
@Data
public class AtpCheckRequest {

    /** AUTO（默认，先 ATP 后 CTP）/ ATP_ONLY / CTP_ONLY */
    private String mode;

    /**
     * 改单场景排除自己：查的是某张销售行，它自身不该再占自己的量。
     * 对应 ERP 销售行 itemId（{@code SalesDemandLine.itemId}）。
     */
    private Long excludeSalesItemId;

    private List<AtpCheckLine> lines = new ArrayList<>();
}
