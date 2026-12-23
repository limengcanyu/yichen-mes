package com.yichen.mes.base.dto;

/**
 * 班次出口（M36-A）。{@code endTime} 由服务端算好（跨夜班显示成 25:00 这类「超过 24 点」的形式
 * 容易让人误读，这里直接给 {@code 次日 06:00}）。
 */
public record ShiftView(Long id,
                        String code,
                        String name,
                        String startTime,
                        Integer minutes,
                        String endTime,
                        Boolean enabled,
                        Integer seq,
                        String remark) {
}
