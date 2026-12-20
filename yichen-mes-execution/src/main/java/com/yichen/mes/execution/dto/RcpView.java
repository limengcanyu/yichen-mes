package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 粗能力（RCCP，M26）：把「还没开工的活」按工艺路线的工序工时折算成「资源组 × 日期」的负荷，
 * 与这些资源组的可用产能对比，回答「按现在这份计划，未来两周哪组会爆」。
 *
 * <p>三个页面的分工不可混：MRP 净需求 = 要什么；<b>本页 = 还没开工的活干不干得完</b>；
 * APS 产能负荷图 = 已经排下去的活每台还剩多少。
 */
@Data
public class RcpView {

    private LocalDate from;

    private LocalDate to;

    /** 查询天数 */
    private Integer days;

    private boolean onlyKey;

    private boolean includeUnscheduled;

    /** 资源组 × 日期（非工作日不产出行） */
    private List<RcpCell> cells = new ArrayList<>();

    private RcpSummary summary = new RcpSummary();

    /** 无法定位资源的需求（最多 20 条，`unassignedCount` 是总数） */
    private List<RcpUnassigned> unassigned = new ArrayList<>();

    /** 口径提示（ERP 不可用、主数据缺失等） */
    private List<String> notes = new ArrayList<>();
}
