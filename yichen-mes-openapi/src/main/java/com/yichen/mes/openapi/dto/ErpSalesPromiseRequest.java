package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/** ERP 销售承诺日写请求（与 ERP SalesPromiseWriteRequest 字段一一对应，M28） */
@Data
public class ErpSalesPromiseRequest {

    private String idempotencyKey;

    private List<Line> items;

    @Data
    public static class Line {

        /** ERP 销售订单明细 id */
        private Long itemId;

        private LocalDate promisedDate;
    }
}
