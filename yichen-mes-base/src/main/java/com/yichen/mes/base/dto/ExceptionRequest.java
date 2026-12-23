package com.yichen.mes.base.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDate;

/**
 * 日期例外入参（M36-A）：按日期 upsert，同一日历同一天只允许一条。
 */
public record ExceptionRequest(@JsonFormat(pattern = "yyyy-MM-dd") LocalDate date,
                               String type,
                               String overrideStartTime,
                               Integer workMinutes,
                               String remark) {
}
