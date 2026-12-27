package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 成本缺口台账的汇总与分页结果（M107）。
 * {@code summary} 是**全量筛选结果**的汇总，不是当前页（设计 §6.1）。
 */
@Data
public class CostGapPage {

    private List<CostGapRow> records = new ArrayList<>();

    private long total;

    private long pageNum;

    private long pageSize;

    private Summary summary = new Summary();

    @Data
    public static class Summary {
        /** 缺口行数 */
        private long gapLines;
        /** 涉及领料单数（distinct doc_no） */
        private long gapDocs;
        /** 缺口数量合计（Σ issue_qty） */
        private BigDecimal gapQty = BigDecimal.ZERO;
    }
}
