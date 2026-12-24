package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * ERP 可选序列号（M67，对应 ERP {@code GET /open/v1/inventory/serials} 的返回）。
 *
 * <p>只读投影：MES 不建序列号主数据（设计 D2），每次打开选号弹窗实时拉一次。
 */
@Data
public class ErpSerialDto {

    private String serialNo;

    private BigDecimal quantity;

    private BigDecimal costPrice;

    private LocalDate productionDate;

    private LocalDate warrantyEnd;

    /** NONE / PENDING / PASSED / FAILED */
    private String inspectionStatus;
}
