package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * Outbox 事件表：跨系统通知（完工回写 ERP 等）先落本地事务，再由二期消费者投递。
 * 状态：NEW / SENT / FAILED。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_outbox")
public class OutboxEvent extends BaseEntity {

    /** 事件主题，如 WO_COMPLETED */
    private String topic;

    /** 事件负载（JSON 文本） */
    private String payload;

    /** NEW / SENT / FAILED */
    private String sendStatus;

    private Integer retryCount;

    private LocalDateTime sentAt;
}
