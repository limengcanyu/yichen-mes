package com.yichen.mes.collector.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 未分类区间查询行（MyBatis 用 setter 注入，不用 record） */
@Data
public class SpanRow {

    private Long id;

    private Long equipmentId;

    private String equipmentCode;

    private String equipmentName;

    private LocalDateTime startTime;

    private LocalDateTime endTime;
}
