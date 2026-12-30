package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外发料请求（ERP {@code POST /open/v1/purchase/subcontracts/{bizNo}/issues}，M119 契约）。
 *
 * <p>整单一次提交（不像普通领料逐行调出库）：ERP 的委外发料接口本身支持多行，
 * 一次调用挂一个幂等键，重试时整单回放，不会漏行也不会重复扣。</p>
 */
@Data
public class ErpSubcontractIssueRequest {

    private String idempotencyKey;

    /**
     * 对方单号（M124）：MES 领料单号。ERP 落到 {@code pur_subcontract_issue.external_no}，
     * 是「按单号回填成本 / 对账」的唯一精确键——不传只能靠物料+数量+日期猜，同委外单多张时会错配。
     */
    private String externalNo;

    private LocalDate issueDate;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private Long materialId;
        /** ERP 组件行号（同物料多行时必须传，MES 默认不传） */
        private Integer componentLineNo;
        private BigDecimal quantity;
        private String batchNo;
    }
}
