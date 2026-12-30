package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外加工单创建请求（ERP {@code POST /open/v1/purchase/subcontracts}，M118 契约）。
 *
 * <p>{@code sourceType=MES_WO}/{@code sourceRef=工单号} 是 ERP 的业务去重键之一：
 * 同一张工单重复下发，ERP 会按 (external_no, source_ref) 回同一张单，不会建两张。</p>
 */
@Data
public class ErpSubcontractWriteRequest {

    private String idempotencyKey;

    private String externalNo;

    private String sourceType = "MES_WO";

    private String sourceRef;

    private Long supplierId;

    private Long warehouseId;

    private LocalDate subcontractDate;

    private String remark;

    private List<Item> items = new ArrayList<>();

    @Data
    public static class Item {
        private Long materialId;
        /** 成品编码：MES 与 ERP 的物料 ID 不同源，ERP 侧 ID 查不到时按编码兜底 */
        private String materialCode;
        private BigDecimal quantity;
        private BigDecimal unitPrice;
        private List<Component> components = new ArrayList<>();
    }

    @Data
    public static class Component {
        private Long materialId;
        /** 组件编码：同上 */
        private String materialCode;
        private BigDecimal qtyPerUnit;
    }
}
