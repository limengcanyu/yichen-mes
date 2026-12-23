package com.yichen.mes.base.dto;

/**
 * 班次保存入参（M36-A）：整表替换，id 不参与（保存 = 先逻辑删后插）。
 */
public record ShiftRequest(String code,
                           String name,
                           String startTime,
                           Integer minutes,
                           Boolean enabled,
                           Integer seq,
                           String remark) {
}
