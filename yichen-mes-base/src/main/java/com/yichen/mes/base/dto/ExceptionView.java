package com.yichen.mes.base.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDate;

/**
 * 日期例外出口（M36-A）。
 */
public record ExceptionView(Long id,
                            @JsonFormat(pattern = "yyyy-MM-dd") LocalDate date,
                            String type,
                            String overrideStartTime,
                            Integer workMinutes,
                            String remark) {
}
