package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * Outbox 事件视图：列表不返回 payload（可能几十 KB），详情才带。
 */
@Data
public class OutboxEventView {

    private Long id;

    private String topic;

    /** 业务单号（M107 起由 payload 回填）；历史事件可能为空 */
    private String docNo;

    /** NEW / SENT / FAILED / DEAD */
    private String sendStatus;

    private Integer retryCount;

    private LocalDateTime sentAt;

    private LocalDateTime nextRetryAt;

    private String lastError;

    private LocalDateTime createdTime;

    /** 仅详情接口返回 */
    private String payload;
}
