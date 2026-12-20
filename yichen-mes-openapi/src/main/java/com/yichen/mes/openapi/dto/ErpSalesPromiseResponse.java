package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/**
 * ERP 销售承诺日写响应（与 ERP SalesPromiseWriteResponse 一一对应，M28）。
 *
 * <p>lateVsRequest 由 ERP 回算，MES 直接透出，不再自己比一遍。
 */
@Data
public class ErpSalesPromiseResponse {

    private int accepted;

    private List<Item> items;

    @Data
    public static class Item {

        private Long itemId;

        private String orderNo;

        private LocalDate promisedDate;

        private LocalDate deliveryDate;

        private Boolean lateVsRequest;
    }
}
