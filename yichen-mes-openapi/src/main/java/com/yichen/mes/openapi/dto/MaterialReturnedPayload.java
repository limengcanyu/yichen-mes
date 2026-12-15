package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * Outbox 主题 MATERIAL_RETURNED 的载荷（领料红冲，由 execution 模块 MaterialIssueServiceImpl 写入）。
 * 结构与 MATERIAL_ISSUED 同构，复用 ERP 仓库配置；行号参与幂等键并加 :RET 后缀，与出库键区分。
 */
@Data
public class MaterialReturnedPayload {

    private String issueDocNo;

    private String workOrderDocNo;

    private List<Line> lines;

    @Data
    public static class Line {
        private Integer lineNo;
        private Long materialId;
        private BigDecimal quantity;
        private String batchNo;
    }
}
