package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 工单用料差异视图：应耗（BOM 标准）vs 实耗（已领 − 已退）。
 * <p>
 * 口径见 docs/material-variance-design.md：标准需求固定，差异只呈现，不反过来改需求；
 * 部分退料同时减少净耗用与已冲量（M18 起净额是倒冲封顶口径），未再补领就完工会被 30039 拦。
 */
@Data
public class MaterialVarianceView {

    private Long orderId;

    private String orderDocNo;

    private BigDecimal planQty;

    /** 无 BOM 时为空 */
    private String bomCode;

    private String bomVersion;

    /** 按 ACTIVE BOM 组件逐行 */
    private List<Line> lines = new ArrayList<>();

    /** 工单领了但 BOM 没有的物料（计划外领料），不计差异 */
    private List<Extra> extraLines = new ArrayList<>();

    /** M19：整单退料按原因汇总（只列发生过的原因，顺序：料废 → 工艺变更 → 超领退回 → 其他） */
    private List<ReasonQty> returnedByReason = new ArrayList<>();

    /** M20：整单报废按原因汇总（顺序：来料不良 → 加工损坏 → 试验消耗 → 其他） */
    private List<ReasonQty> scrappedByReason = new ArrayList<>();

    /**
     * 成本是否齐全（M21-B）：任一行「有领料但已发成本为 0」即 false。
     * 历史单在回填前是 false —— 界面显示"未回填"，绝不当成零成本。
     */
    private boolean costed;

    /** 整单已发成本（ERP 出库回传合计） */
    private BigDecimal totalIssuedCost;

    /** 整单已退成本（ERP 退料入库回传合计） */
    private BigDecimal totalReturnedCost;

    /** 整单净耗成本 = 已发 − 已退 */
    private BigDecimal totalNetCost;

    /** 整单差异金额（**估算**：差异数量 × 行单位成本） */
    private BigDecimal totalVarianceCost;

    /** 整单报废损失（**估算**：报废数量 × 行单位成本） */
    private BigDecimal totalScrappedCost;

    /** 退料/报废按原因拆分的数量（行级与整单级共用） */
    @Data
    public static class ReasonQty {

        /** 码：退料用 ReturnReasons，报废用 ScrapReasons */
        private String reason;

        /** 中文名 */
        private String reasonLabel;

        private BigDecimal qty;
    }

    @Data
    public static class Line {

        private Long materialId;

        private String materialCode;

        /** BOM 标准需求（含损耗率），口径与领料建议/齐套/倒冲一致 */
        private BigDecimal demandQty;

        /** 已发料数量（ISSUED 单据的行合计） */
        private BigDecimal issuedQty;

        /** 已退料数量 */
        private BigDecimal returnedQty;

        /** 该物料退料按原因拆分（M19，仅列发生过的原因） */
        private List<ReasonQty> returnedByReason = new ArrayList<>();

        /** 已发成本（M21-B，ERP 出库回传） */
        private BigDecimal issuedCostAmount;

        /** 已退成本（M21-B，ERP 退料入库回传） */
        private BigDecimal returnedCostAmount;

        /** 净耗成本 = 已发 − 已退 */
        private BigDecimal netCostAmount;

        /** 单位成本 = 已发成本 / 已发数量（数量为 0 时为 null，不是 0） */
        private BigDecimal unitCost;

        /** 差异金额（估算：差异数量 × 单位成本；无单位成本时 null） */
        private BigDecimal varianceCostAmount;

        /** 报废损失（估算：报废数量 × 单位成本；无单位成本时 null） */
        private BigDecimal scrappedCostAmount;

        /** 已报废数量（M20）：料废/损坏，不回可用库存，也不从净耗里扣 */
        private BigDecimal scrappedQty;

        /** 该物料报废按原因拆分（M20，仅列发生过的原因） */
        private List<ReasonQty> scrappedByReason = new ArrayList<>();

        /** 净耗用 = 已发 − 已退 */
        private BigDecimal netQty;

        /** 差异 = 净耗 − 需求：正超耗、负少耗 */
        private BigDecimal variance;

        /** 该组件是否开启倒冲 */
        private Boolean backflush;

        /** OVER 超耗 / UNDER 少耗（负差异） / MATCH 相符 */
        private String verdict;
    }

    @Data
    public static class Extra {

        private Long materialId;

        private String materialCode;

        private BigDecimal issuedQty;

        private BigDecimal returnedQty;

        /** 已报废数量（M20） */
        private BigDecimal scrappedQty;

        private BigDecimal netQty;

        /** 计划外用料同样带成本，方便看"多领了多少钱" */
        private BigDecimal issuedCostAmount;

        private BigDecimal returnedCostAmount;

        private BigDecimal netCostAmount;
    }
}
