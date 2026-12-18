package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 产能负荷的一格：某工位某一天的「已排 / 可用」 */
@Data
public class ApsLoadCell {

    private LocalDate date;
    private Long stationId;
    private String stationCode;
    private String stationName;
    /** 该工位当天用的日历（回退后的实际日历，看负荷算错没） */
    private String calendarCode;
    /**
     * 并行产能（base_station.capacity）：这台工位同时能加工几件，1 = 串行。
     * 只用于展示「×N」，已排分钟已经按并行度折算过墙钟，分母仍是日可用分钟。
     */
    private Integer capacity;
    /** 日可用分钟（日历 day_minutes，非工作日为 0 时不出行） */
    private Long capacityMinutes;
    /** 已排分钟：APPLIED 方案里 SCHEDULED 明细落在当天班次内的部分（按班次裁，恒 ≤ capacity） */
    private Long loadMinutes;
    /** 利用率 = load / capacity，保留 3 位；capacity 为 0 时给 null */
    private BigDecimal utilization;
    /** 这天已排满（load == capacity）：没有余量，再插单必然挤到别的日子 */
    private Boolean full;
}
