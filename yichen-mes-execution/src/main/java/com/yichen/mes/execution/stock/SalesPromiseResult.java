package com.yichen.mes.execution.stock;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/**
 * 销售承诺写回结果（M28，ERP 原样回传）。
 *
 * <p>`lateVsRequest` 由 ERP 回算（承诺晚于客户要求日），MES 直接用，不再自己比一遍——
 * 两处各算一次，口径改一处就分叉；而「要求日为空退回订单日期」的兜底本来就在 ERP。
 */
@Data
public class SalesPromiseResult {

    private int accepted;

    private List<Item> items;

    @Data
    public static class Item {

        private Long itemId;

        private String orderNo;

        private LocalDate promisedDate;

        /** 客户要求日（ERP 侧已做「行交期为空退订单日期」的兜底） */
        private LocalDate deliveryDate;

        /** 承诺日晚于客户要求日；要求日未知时为 null */
        private Boolean lateVsRequest;
    }
}
