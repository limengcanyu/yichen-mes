package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDate;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;

/** 工序在某一天占用的分钟 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CtpSlice {

    private LocalDate date;

    private long minutes;
}
