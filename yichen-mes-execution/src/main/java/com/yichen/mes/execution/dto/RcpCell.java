package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 粗能力（RCCP）的一个格子：某资源组某天的负荷与可用产能。
 *
 * <p>与 APS 产能负荷图（{@code ApsLoadCell}）的区别：那边是「工位 × 日、已排程的占用分钟」，
 * 这边是「工位类型 × 日、未排程需求折算的工作分钟」。两张表的口径差异与换算见
 * {@code docs/mrp-rough-cut-capacity-design.md} §3.5。
 */
@Data
public class RcpCell {

    /** 资源组 = 工位类型（{@code base_station.station_type}） */
    private String stationType;

    private LocalDate date;

    /** 负荷（工作分钟）：所有需求在该组该日的工作量之和，<b>可以超过</b> capacityMinutes（多个需求叠加） */
    private Long loadMinutes;

    /** 可用（分钟）= Σ 该组可用工位的（日历日分钟 × 并行度） */
    private Long capacityMinutes;

    /** 该组可用工位数（提示「这个池里有几台」） */
    private Integer stationCount;

    /** load / capacity，3 位；capacity 为 0 时为 null */
    private BigDecimal utilization;

    /** 超载：load > capacity（> 100%）。RCCP 的核心输出，不能压成 100% */
    private Boolean overloaded;
}
