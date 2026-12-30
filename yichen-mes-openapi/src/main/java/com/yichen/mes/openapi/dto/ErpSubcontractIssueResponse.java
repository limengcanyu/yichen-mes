package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 委外发料响应（ERP M119 契约）：发料单号 + 本次成本 + 各组件发料后的待发量。 */
@Data
public class ErpSubcontractIssueResponse {

    private String bizNo;

    private String externalNo;

    /** ERP 发料单号（SCL + 期间） */
    private String issueNo;

    /** 过账行数 */
    private Integer postedLines;

    /** 本次发料的出库实际成本合计 */
    private BigDecimal totalCostAmount;

    /**
     * 行级成本（M124）：顺序与请求 {@code lines} 一致（ERP 过账按请求顺序编 {@code lineNo} 1..N）。
     * 为空表示 ERP 侧没给出行明细（老版本或异常），此时不按合计硬摊，留给回填接口补。
     */
    private List<IssueLine> lines = new ArrayList<>();

    /** 本次涉及物料的待发量（ERP 权威口径，页面据此刷新） */
    private List<ComponentPending> componentPending = new ArrayList<>();

    /** 同键同体重放时为 true */
    private boolean idempotent;

    @Data
    public static class IssueLine {
        private Integer lineNo;
        private Long materialId;
        private BigDecimal quantity;
        private BigDecimal costAmount;
        private BigDecimal unitCost;
        private String batchNo;
    }

    @Data
    public static class ComponentPending {
        private Long materialId;
        private Integer lineNo;
        private BigDecimal requiredQty;
        private BigDecimal issuedQty;
        private BigDecimal pendingQty;
    }
}
