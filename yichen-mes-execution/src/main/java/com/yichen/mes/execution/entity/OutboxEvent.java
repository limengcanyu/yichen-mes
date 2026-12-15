package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * Outbox 事件表：跨系统通知（完工回写 ERP 等）先落本地事务，再由投递器异步推送到外部系统。
 * 投递状态：NEW / SENT / FAILED（可重试）/ DEAD（终止，需人工介入）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_outbox")
public class OutboxEvent extends BaseEntity {

    /** 事件主题，如 WO_COMPLETED */
    private String topic;

    /** 事件负载（JSON 文本） */
    private String payload;

    /** NEW / SENT / FAILED / DEAD */
    private String sendStatus;

    private Integer retryCount;

    private LocalDateTime sentAt;

    /** 最近一次投递结果说明 / 失败原因（成功时也记录结果单号便于追溯） */
    private String lastError;

    /** 指数退避：下次允许投递时间，为空表示立即可投 */
    private LocalDateTime nextRetryAt;
}
