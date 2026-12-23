package com.yichen.mes.collector.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 未分类的停机区间（补原因用） */
@Data
public class UnclassifiedSpanView {

    private Long id;

    private Long equipmentId;

    private String equipmentCode;

    private String equipmentName;

    private LocalDateTime startTime;

    /** 空=仍在停机 */
    private LocalDateTime endTime;

    /** 窗口内时长（分钟，向下取整） */
    private Long minutes;
}
