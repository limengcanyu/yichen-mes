package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** Outbox 按主题 × 状态聚合的一行（M110 汇总用） */
@Data
public class OutboxStatusCount {

    private String topic;

    /** NEW / SENT / FAILED / DEAD */
    private String sendStatus;

    private int cnt;

    /** 该主题最早一条 DEAD 的创建时间；该主题没有 DEAD 时为 null */
    private LocalDateTime earliestDeadTime;
}
