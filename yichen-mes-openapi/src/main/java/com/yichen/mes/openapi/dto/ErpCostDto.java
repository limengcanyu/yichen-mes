package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** ERP 库存流水成本（M21-A 的 GET /inventory/costs），数量与金额一律正数，方向看 direction */
@Data
public class ErpCostDto {

    private String bizNo;
    private Long materialId;
    private Long warehouseId;
    private String batchNo;
    private BigDecimal quantity;
    /** IN / OUT */
    private String direction;
    private BigDecimal unitCost;
    private BigDecimal costAmount;
    private LocalDateTime transTime;
}
