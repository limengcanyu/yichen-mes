package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 粗能力（RCCP）统计：页面统计卡与提示条直接读它，保证「卡片上的数字 = 表格里的行数」。
 */
@Data
public class RcpSummary {

    /** 参与折算的资源组数 */
    private Integer groupCount = 0;

    /** 格子数（资源组 × 工作日） */
    private Integer cellCount = 0;

    /** 超载格数（load > capacity） */
    private Integer overloadedCells = 0;

    private Long totalLoadMinutes = 0L;

    private Long totalCapacityMinutes = 0L;

    /**
     * 落在 [from, to] 之外的分钟合计：倒推可能退到窗口外，丢掉不计数会让「负荷总量」小于真实工作量。
     */
    private Long outOfWindowMinutes = 0L;

    /** 其中日期早于今天的部分（含在 outOfWindowMinutes 内）：这些需求已经该开工了 */
    private Long overdueMinutes = 0L;

    /** 已过开工日的需求条数 */
    private Integer overdueDemandCount = 0;

    /** 参与折算的需求条数（A 净需求行 + B1 未开工工单 + B2 已下达工单） */
    private Integer demandCount = 0;

    /** B1 来源：未开工、未排程的工单数 */
    private Integer unscheduledOrderCount = 0;

    /** B2 来源：参与的未完成工序任务数 */
    private Integer releasedTaskCount = 0;

    /** B2 正排后超过工单交期的工单数（「已下达的活赶不上交期」） */
    private Integer lateOrderCount = 0;

    /** 无法定位资源的分钟（工序没有工位类型 / 该类型没有可用工位 / 装不下）——不能静默丢 */
    private Long unassignedMinutes = 0L;

    private Integer unassignedCount = 0;

    /** 有缺口但没有工艺路线（A 源）或工单没有路由（B 源）的需求条数 */
    private Integer noRoutingCount = 0;

    /** 没有需求日/交期，无法落桶的需求条数 */
    private Integer noDueDateCount = 0;

    /** 净需求未知（供给算不出来）而跳过的行数 */
    private Integer unknownSkippedCount = 0;

    /** 总负荷是否全部落进窗口（false 时页面必须提示「有 X 分钟在窗口外」） */
    public boolean isFullyInWindow() {
        return outOfWindowMinutes == null || outOfWindowMinutes == 0L;
    }

    /** 平均利用率（仅作展示参考，按分钟口径） */
    public BigDecimal getUtilization() {
        if (totalCapacityMinutes == null || totalCapacityMinutes == 0L || totalLoadMinutes == null) {
            return null;
        }
        return BigDecimal.valueOf(totalLoadMinutes)
                .divide(BigDecimal.valueOf(totalCapacityMinutes), 3, java.math.RoundingMode.HALF_UP);
    }
}
