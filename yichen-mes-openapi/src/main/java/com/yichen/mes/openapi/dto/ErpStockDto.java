package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** ERP 结存（/open/v1/inventory/stocks 的记录） */
@Data
public class ErpStockDto {

    private Long materialId;

    private Long warehouseId;

    private String batchNo;

    /** 结存数量 */
    private BigDecimal quantity;
}
