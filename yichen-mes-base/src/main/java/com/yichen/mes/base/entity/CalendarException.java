package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;

/**
 * 日历日期例外（M36-A）：节假日停班、周末加班、半日班。
 *
 * <p>只做「具体某一天」，不做「每年重复」：春节/国庆的调休本来就无法用规则表达，
 * SAP / 用友也是按年维护节假日。
 *
 * <ul>
 *   <li>{@code OFF}：该日没有任何班次（哪怕是周内工作日）</li>
 *   <li>{@code ON}：该日按周模式上班（哪怕是周六）</li>
 *   <li>{@code ON} + {@code workMinutes}：该日只有一段 {@code [开始, 开始+workMinutes)}，
 *       开始默认取首班，可用 {@code overrideStartTime} 改写（「周六 13:00 来 4 小时」）</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_calendar_exception")
public class CalendarException extends BaseEntity {

    public static final String TYPE_OFF = "OFF";
    public static final String TYPE_ON = "ON";

    private Long calendarId;

    private LocalDate exceptionDate;

    /** OFF / ON */
    private String type;

    /** 仅 ON + workMinutes 时生效，'HH:mm' */
    private String overrideStartTime;

    /** 仅 ON 时生效，覆盖当日总分钟 */
    private Integer workMinutes;
}
