package com.yichen.mes.collector.service;

import com.yichen.mes.collector.entity.DevStateSpan;

import java.time.LocalDateTime;
import java.util.List;

/** 设备状态区间维护：由采集 STATE 信号驱动，是设备 OEE 的时间底座 */
public interface StateSpanService {

    /**
     * 应用一次状态上报。
     * 同状态重复上报不新开区间（开区间本身没有结束时间，无需顺延）；
     * 状态变化则关闭旧区间并开新区间。
     *
     * @return 受影响的区间（关闭的旧区间 / 新开的区间），便于测试与排查
     */
    List<DevStateSpan> apply(Long equipmentId, String state, LocalDateTime at);
}
