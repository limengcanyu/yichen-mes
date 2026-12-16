package com.yichen.mes.collector.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 设备原始信号流水：先落库再处理，处理失败也不丢原始数据 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("dev_signal")
public class DevSignal extends BaseEntity {

    private Long deviceId;

    private String appKey;

    /** 设备侧唯一信号号，(tenant, device, signal_id) 唯一 */
    private String signalId;

    /** COUNT / SCRAP / STATE */
    private String signalType;

    private BigDecimal qty;

    /** RUNNING / IDLE / DOWN（STATE 用） */
    private String state;

    private LocalDateTime occurredAt;

    /** 匹配到的工序任务 */
    private Long taskId;

    /** APPLIED / QUEUED / UNMATCHED / REJECTED */
    private String processStatus;

    private String processMsg;
}
