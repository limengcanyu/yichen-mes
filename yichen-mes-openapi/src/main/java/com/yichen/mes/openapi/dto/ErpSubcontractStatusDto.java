package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外加工单状态（ERP {@code GET /open/v1/purchase/subcontracts?externalNos=}，M119 起带组件明细）。
 *
 * <p>MES 只读它的组件待发量：发料上限、页面「还能发多少」都用 ERP 的口径，不在 MES 重算。</p>
 */
@Data
public class ErpSubcontractStatusDto {

    private String bizNo;

    private String externalNo;

    private String sourceRef;

    private String status;

    private List<Item> items = new ArrayList<>();

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal quantity;
        private BigDecimal unitPrice;
        /** 已收数量（M120 ERP 新增） */
        private BigDecimal receivedQty;
        /** 待收量 = quantity − receivedQty（M120 ERP 新增）：收货上限就用它，MES 不再自己减 */
        private BigDecimal pendingQty;
        private List<Component> components = new ArrayList<>();
    }

    @Data
    public static class Component {
        private Integer lineNo;
        private Long materialId;
        private String materialCode;
        private String materialName;
        private BigDecimal qtyPerUnit;
        private BigDecimal requiredQty;
        private BigDecimal issuedQty;
        /** M121：已退数量（ERP 委外退货累计） */
        private BigDecimal returnedQty;
        /** M121：可退数量（已发 − 已退 − 按收货比例消耗，只有 ERP 算得准，MES 不自己减） */
        private BigDecimal returnableQty;
        private BigDecimal pendingQty;
    }
}
