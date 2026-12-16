package com.yichen.mes.collector.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 单条信号处理结果（设备侧据此判断是否需要重推） */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SignalResult {

    private String signalId;

    /** APPLIED / QUEUED / UNMATCHED / REJECTED / DUPLICATE */
    private String status;

    private String message;
}
