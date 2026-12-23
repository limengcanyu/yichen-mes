package com.yichen.mes.report.service;

import java.time.LocalDateTime;

/**
 * 一段班次区间（M36-B）：报表侧把 {@code CalendarSlotPort.Slot} 转成它再交给计算器，
 * 计算器因此不依赖 base 模块，单测只构造两个时间点即可。
 */
public record ShiftInterval(LocalDateTime start, LocalDateTime end) {
}
