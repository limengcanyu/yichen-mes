package com.yichen.mes.collector.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 单条信号 */
@Data
public class SignalItem {

    /** 设备侧唯一信号号（重推幂等） */
    private String signalId;

    /** COUNT / SCRAP / STATE */
    private String signalType;

    /** 计数，缺省 1 */
    private BigDecimal qty;

    /** STATE 用：RUNNING / IDLE / DOWN */
    private String state;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime occurredAt;
}
