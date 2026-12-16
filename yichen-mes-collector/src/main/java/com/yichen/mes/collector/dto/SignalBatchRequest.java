package com.yichen.mes.collector.dto;

import lombok.Data;

import java.util.List;

/** 设备一次推送的信号批次 */
@Data
public class SignalBatchRequest {

    private List<SignalItem> signals;
}
