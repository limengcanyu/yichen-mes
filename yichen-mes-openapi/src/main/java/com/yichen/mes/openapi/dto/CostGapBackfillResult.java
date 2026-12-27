package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 一键补齐的结果（M107 领料 + M109 退料）。
 * 口径见 docs/material-cost-gap-design.md §6.2：{@code pricedLines} 是「服务处理过的行数」，
 * 不是「这次补上的缺口行数」——整单覆盖写的语义如此。
 */
@Data
public class CostGapBackfillResult {

    /** 实际交给回填服务的单号数 */
    private int requestedDocs;

    /** 缺口单号超过上限（50）被截断；页面要提示「还有单据未处理」 */
    private boolean truncated;

    /** 服务侧报「已定价」的行数 = {@code issuePricedLines + returnCorrectedLines}（M109 扩口径） */
    private int pricedLines;

    /** 其中补齐的领料成本行数（M109 单列，避免「pricedLines 到底是啥」的歧义） */
    private int issuePricedLines;

    /** 其中被纠正的退料成本行数（M109：写偏的改成应回写值、没写的补上） */
    private int returnCorrectedLines;

    /** 服务侧跳过（已有金额 / 查不到领料行）的行数 */
    private int skippedLines;

    /**
     * 其中「批次对不上、按物料级 DEFAULT 单价 × 本行数量兜底」的行数。
     * 真机 MES_OUT 流水绝大多数落 DEFAULT（MES 有批次），不给这个数字用户看不出「补的是估算值」。
     */
    private int fallbackLines;

    /** ERP 查不到成本流水的单号（多半是事件没推成功），不写 0、不报错 */
    private List<String> missingDocs = new ArrayList<>();

    /** 补齐后剩余的缺口行数——本接口唯一的收敛证明 */
    private long gapLinesAfter;
}
