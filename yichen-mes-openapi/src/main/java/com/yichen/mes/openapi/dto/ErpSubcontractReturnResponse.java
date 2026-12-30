package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外退料回执（ERP M121 契约）：ERP 权威计算的退回成本 + 退后每行组件状态。
 *
 * <p>{@code lines} 是本批退货单的明细（物料 + 数量 + 成本），MES 按它把成本回写到原领料行；
 * {@code components} 是退后的组件状态，页面「已退 / 可退」用它一次刷到最新。</p>
 */
@Data
public class ErpSubcontractReturnResponse {

    private String bizNo;

    private String externalNo;

    /** ERP 退货单号（SCT + 期间），MES 日志必存 */
    private String returnNo;

    private Integer postedLines;

    /** 退回仓库的组件成本合计（= 借 1405 / 贷 1408 的金额） */
    private BigDecimal totalCostAmount;

    /** 本次退货明细（按行成本，M21-B 的成本台账要用） */
    private List<ReturnLine> lines = new ArrayList<>();

    /** 退回后各组件状态（ERP 权威口径，「可退量」只有 ERP 算得准） */
    private List<ComponentState> components = new ArrayList<>();

    /** 同键同体重放时为 true */
    private boolean idempotent;

    @Data
    public static class ReturnLine {
        private Integer lineNo;
        private Long materialId;
        private BigDecimal quantity;
        private BigDecimal costAmount;
        private BigDecimal unitCost;
    }

    @Data
    public static class ComponentState {
        private Long materialId;
        private String materialCode;
        private BigDecimal issuedQty;
        private BigDecimal returnedQty;
        private BigDecimal returnableQty;
    }
}
