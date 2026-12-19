package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * ERP 开放平台请购单入参（与 ERP OpenApiRequisitionService 的 RequisitionWriteRequest 字段一一对应）。
 * 字段名改了两侧必须同步，否则 Jackson 静默丢字段。
 */
@Data
public class ErpRequisitionRequest {

    private String idempotencyKey;

    private String externalNo;

    private LocalDate requestDate;

    private String remark;

    private List<Line> lines;

    @Data
    public static class Line {
        private Long materialId;
        private BigDecimal quantity;
        /** 需求到货日（M24-F）：MRP 需求日，ERP 侧为 pur_requisition_item.delivery_date */
        private LocalDate deliveryDate;
        private BigDecimal price;
        private String remark;
    }
}
