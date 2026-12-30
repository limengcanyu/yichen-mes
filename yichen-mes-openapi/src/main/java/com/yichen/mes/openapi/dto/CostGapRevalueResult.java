package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 完工成本收口结果（M125）。
 *
 * <p>{@code unsplitBefore/After} 与 ERP 的 {@code RECEIPT_UNSPLIT} 同口径（三列全 NULL 才算未拆），
 * 前后对比能直接证明「补分项没有动金额」——若金额被动过，缺分项的笔数会下降但
 * 生产成本报表的 {@code wipDiff} 会跟着变。
 */
@Data
public class CostGapRevalueResult {

    private int scanned;

    private int revalued;

    private int skipped;

    private int failed;

    private long unsplitBefore;

    private BigDecimal unsplitAmountBefore;

    private long unsplitAfter;

    private BigDecimal unsplitAmountAfter;

    private boolean dryRun;

    private List<CostGapRevalueRow> rows;
}
