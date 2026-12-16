package com.yichen.mes.collector.service;

import com.yichen.mes.collector.dto.SignalBatchRequest;
import com.yichen.mes.collector.dto.SignalResult;
import com.yichen.mes.collector.entity.CollectorDevice;

import java.util.List;

/** 采集信号处理：先落原始流水，再匹配任务聚合成桶，必要时 flush 成报工单 */
public interface CollectorSignalService {

    List<SignalResult> ingest(CollectorDevice device, SignalBatchRequest request);
}
