package com.yichen.mes.execution.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;

/** 报工请求 */
@Data
public class ReportRequest {

    /** 合格数量 */
    @NotNull(message = "合格数量不能为空")
    @DecimalMin(value = "0", message = "合格数量不能为负")
    private BigDecimal qualifiedQty;

    /** 不合格/报废数量（可空，默认 0） */
    @DecimalMin(value = "0", message = "报废数量不能为负")
    private BigDecimal scrapQty;

    /** 实际工时（分钟，可空） */
    private Integer workMinutes;

    /** 客户端幂等键：同工序 + 同幂等键的重复提交返回原报工单 */
    private String clientRef;
}
