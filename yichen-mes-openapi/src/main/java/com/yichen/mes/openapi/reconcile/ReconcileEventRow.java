package com.yichen.mes.openapi.reconcile;

import lombok.Data;

import java.time.LocalDateTime;

/** Outbox 事件的对账投影（M106）：一张单据可能对应多条事件，全部拉回来由服务层聚合判定 */
@Data
public class ReconcileEventRow {

    private String docNo;

    private String topic;

    /** NEW / SENT / FAILED / DEAD */
    private String sendStatus;

    private Integer retryCount;

    /** 最近一次投递失败原因（成功时是投递结果摘要） */
    private String lastError;

    private LocalDateTime createdTime;
}
