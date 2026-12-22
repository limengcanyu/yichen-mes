package com.yichen.mes.collector.service;

import com.yichen.mes.collector.dto.ChannelProbeResult;
import com.yichen.mes.collector.entity.DevChannel;

/**
 * 采集轮询：读点位 → 换算成 COUNT/SCRAP/STATE → 调既有 ingest 落信号。
 * 测试连接与立即采集走同一条读路径，区别只在要不要写信号（ingest=false 时纯读）。
 */
public interface CollectorPollService {

    /**
     * @param ingest true=写信号（定时任务/立即采集）；false=只读（测试连接）
     */
    ChannelProbeResult poll(DevChannel channel, boolean ingest);
}
