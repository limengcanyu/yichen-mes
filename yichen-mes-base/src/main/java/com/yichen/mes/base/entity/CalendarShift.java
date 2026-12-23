package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 日历班次（M36-A）：一天可以上几个班、每班几点到几点。
 *
 * <p>用「开始时刻 + 时长」而不是「开始 + 结束」：跨夜班（22:00 起 480 分）不必让每个消费点
 * 去判 end &lt; start 的方向，时长直接参与排程累减；一天的总分钟天然是 Σminutes。
 * {@code start + minutes} 允许越过 24:00，那就是跨夜班。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_calendar_shift")
public class CalendarShift extends BaseEntity {

    private Long calendarId;

    /** 展示顺序，不参与计算（计算按 startTime 排序） */
    private Integer seq;

    private String code;

    private String name;

    /** 'HH:mm' */
    private String startTime;

    /** 班次时长（分钟），1..1440 */
    private Integer minutes;

    private Boolean enabled;
}
