package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * MRP 毛需求结果（M24-A）：销售订单 → 逐层 BOM 展开 → 自制件 / 采购件两张清单。
 *
 * <p><b>只出毛需求</b>：不减库存、不减在途、不减在制（M24-B 才做净需求）。
 * 页面必须显式说明，否则计划员会照着毛需求把仓里已有的货再买一遍。
 */
@Data
public class MrpResult {

    private LocalDate from;

    private LocalDate to;

    /** ERP 不可用（未启用 / 超时 / 签名失败）：清单为空但「没有需求」是两件事 */
    private boolean erpMissing;

    private String message;

    /** 参与汇总的销售订单张数（去重） */
    private Integer orderCount = 0;

    /** 需求行数（销售订单明细行） */
    private Integer demandLineCount = 0;

    /** 物料数（去重）：M24-E 起按 {@code (物料, 交期)} 拆行，行数不再等于物料数 */
    private Integer materialCount = 0;

    /** 计划行数 = makeCount + buyCount（M24-E） */
    private Integer lineCount = 0;

    /** 自制件行数 */
    private Integer makeCount = 0;

    /** 采购件行数 */
    private Integer buyCount = 0;

    /** 自制件毛需求（需要开工的成品/半成品） */
    private List<MrpLine> makeLines = new ArrayList<>();

    /** 采购件毛需求（需要买的料） */
    private List<MrpLine> buyLines = new ArrayList<>();

    private List<MrpSkip> skipped = new ArrayList<>();

    /** 口径提示（无 BOM 按采购处理等） */
    private List<String> notes = new ArrayList<>();

    // ---------------- 净需求（M24-B） ----------------

    /** true = 已抵减供给（净需求口径）；false = 毛需求 */
    private boolean netMode;

    /** 库存未知（ERP 未启用/调用失败）：全部行 netQty=null，不能当 0 抵减 */
    private boolean stockUnknown;

    /** 在途未知：仅有采购件受影响（这些行 netQty=null），自制件照常 */
    private boolean inTransitUnknown;

    /**
     * 采购在途已按到货日分档（M24-F）：false = 已降级到汇总口径，采购件净需求偏乐观。
     *
     * <p>与 {@link #inTransitUnknown} 正交：分档失败但汇总可用 → dated=false / unknown=false；
     * 两者都失败 → dated=false / unknown=true（净需求 null）。
     */
    private boolean inTransitDated;

    /** 有缺口的行数（netQty > 0，M24-E 起按行统计，与表格对得上） */
    private Integer shortageCount = 0;

    /** 已满足的行数（netQty = 0） */
    private Integer satisfiedCount = 0;

    /** 未知的行数（netQty = null） */
    private Integer unknownCount = 0;

    /** 有已计划供给（草稿/已排程工单）的自制件物料数（M24-C） */
    private Integer plannedCount = 0;

    /** 可落单的行数：netQty > 0 且供给已知且（M24-D 起）在围栏内 */
    private Integer releaseableCount = 0;

    /** 本次统计使用的落单围栏天数（M24-D，0 = 不限），仅回显，不参与数量计算 */
    private Integer fenceDays = 0;

    /**
     * 围栏外的行数（M24-D）：有需求日、netQty &gt; 0、且需求日晚于「今天 + fenceDays」。
     *
     * <p>只做统计——净需求数值不受围栏影响（远期缺口照常显示），围栏只在落单时生效。
     * 缺需求日的行归 {@code MISSING_DUE_DATE}，不计入这里。
     */
    private Integer fencedCount = 0;

    // ---------------- 采购提前期偏移（M24-G） ----------------

    /**
     * 已过建议下单日的采购行数：{@code orderDateState == OVERDUE}（该状态本身已按「有缺口」过滤）。
     *
     * <p>页面统计卡与行内红色高亮都读它，保证「标红的行数 = 卡片上的数字」。
     */
    private Integer lateOrderCount = 0;

    /**
     * 未维护采购提前期、却有缺口的采购行数（只能显示「—」，算不出建议下单日）。
     *
     * <p>必须显式提示：{@code lead_time_days} 默认就是 0，功能刚上线时整列都是「—」，
     * 不说明会被当成「没生效」。与 {@code stockUnknown} / {@code inTransitUnknown} 同一原则——
     * 沉默的缺失比错误的数字更难查。
     */
    private Integer leadTimeMissingCount = 0;

    // ---------------- 批量取整（M115） ----------------

    /**
     * 被批量参数（起订量 / 整箱倍数）取整过的采购行数。
     *
     * <p>页面统计卡与行内「取整」标签都读它，保证「有标签的行数 = 卡片上的数字」。
     */
    private Integer lotRoundedCount = 0;

    /**
     * 取整多下的数量合计 = Σ({@code lotSizingQty − netQty})。
     *
     * <p>让计划员能一眼看出「这批单为凑整多下 N，不是需求涨了」；不设时为 0。
     */
    private BigDecimal lotExcessTotal = BigDecimal.ZERO;

    // ---------------- 生产批量（M117） ----------------

    /**
     * 被生产批量（最小生产量 / 舍入倍数）取整过的自制行数。
     *
     * <p>与 {@link #lotRoundedCount} 分开计数：两类件的取整依据不同（供应商起订 vs 产线最小批量），
     * 合成一个数会让页面「采购多买 X、自制多产 Y」的说法无从下手。
     */
    private Integer makeLotRoundedCount = 0;

    /**
     * 自制件取整多产的数量合计 = Σ({@code lotSizingQty − netQty})，只统计自制行。
     *
     * <p>采购侧的多买量在 {@link #lotExcessTotal}，两个数语义不同不能相加。
     */
    private BigDecimal makeLotExcessTotal = BigDecimal.ZERO;

    // ---------------- 需求池（M25） ----------------

    /** 窗口内生效的预测行数（不冲销前） */
    private Integer forecastLineCount = 0;

    /** 窗口内生效的独立需求行数（不参与冲销） */
    private Integer independentLineCount = 0;

    /**
     * 被销售订单冲销掉的预测数量（本窗口）：
     * {@code forecastConsumedQty + forecastRemainingQty = 窗口内生效预测总量}，页面据此自证。
     */
    private BigDecimal forecastConsumedQty = BigDecimal.ZERO;

    /** 冲销后仍进入 MRP 的预测数量 */
    private BigDecimal forecastRemainingQty = BigDecimal.ZERO;
}
