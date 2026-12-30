package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * ERP 委外发料单明细（M124 契约 {@code GET /open/v1/purchase/subcontracts/{bizNo}/issues}）。
 *
 * <p>回填用：发料单头带 {@code externalNo}（MES 领料单号），两头按单号精确匹配，
 * 再用 {@code lines[]} 的行成本落到 MES 领料行。M124 之前的老单 {@code externalNo} 为空，
 * 只能计入「未匹配」——按物料/数量猜会错配，宁可留给人看。</p>
 */
@Data
public class ErpSubcontractIssueView {

    private Long id;

    /** ERP 发料单号（SCL 前缀） */
    private String docNo;

    /** 对方单号（MES 领料单号）；M124 之前的老单为空 */
    private String externalNo;

    private LocalDate issueDate;

    private String status;

    private BigDecimal totalCostAmount;

    private String voucherNo;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private Integer lineNo;
        private Long componentId;
        private Long materialId;
        private String materialCode;
        private BigDecimal quantity;
        private BigDecimal costAmount;
        private BigDecimal unitCost;
        private String batchNo;
    }
}
