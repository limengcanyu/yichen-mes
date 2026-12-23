package com.yichen.mes.base.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 日历 14 天预览（M36-A）：把「引擎算出来的区间」直接摆给用户看。
 *
 * <p>多班次配错了接口不会报错，只会把工序排到奇怪的时间；把区间画出来是唯一能自己核对的手段
 * （与坑 121「两个报表同名词两个数字要在 note 里说清」同一类：不可见的差异一定会被当成 bug）。
 */
public record CalendarPreview(String calendarCode,
                              String calendarName,
                              String workDays,
                              List<Day> days) {

    public record Day(String date,
                      boolean working,
                      long minutes,
                      String exceptionType,
                      List<Slot> intervals) {
    }

    /** 一个班次区间；跨夜班用 endDate 与本日开始区分 */
    public record Slot(String shiftCode,
                       String shiftName,
                       LocalDateTime start,
                       LocalDateTime end) {
    }
}
