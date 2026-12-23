package com.yichen.mes.collector.service;

import com.yichen.mes.collector.entity.DevStateSpan;

import java.time.LocalDateTime;
import java.util.List;

/** 设备状态区间维护：由采集 STATE 信号驱动，是设备 OEE 的时间底座 */
public interface StateSpanService {

    /**
     * 应用一次状态上报（采集侧入口，等价于 {@code apply(equipmentId, state, at, "SIGNAL", null)}）。
     * 同状态重复上报不新开区间（开区间本身没有结束时间，无需顺延）；
     * 状态变化则关闭旧区间并开新区间。
     *
     * @return 受影响的区间（关闭的旧区间 / 新开的区间），便于测试与排查
     */
    default List<DevStateSpan> apply(Long equipmentId, String state, LocalDateTime at) {
        return apply(equipmentId, state, at, "SIGNAL", null);
    }

    /**
     * 应用一次状态变化（M38 起带来源与原因）。
     *
     * <p>为什么加参数而不是另写一套区间逻辑：保养任务开工要把设备置 {@code MAINTENANCE} 并带
     * {@code reason_code=PM}（{@code dev_stop_reason.PM.planned=TRUE}，OEE 据此把这段算成计划停机、不计停机损失）。
     * 若保养自建一套「开区间」，就会和采集的「关旧开新」抢同一设备的开区间
     * （{@code uk_dev_state_span_open} 只允许一条），必然一条插不进去。
     *
     * @param source     SIGNAL=采集上报 / MAINT=保养任务
     * @param reasonCode 停机原因编码，空=未分类；MAINTENANCE 区间传 PM
     */
    List<DevStateSpan> apply(Long equipmentId, String state, LocalDateTime at, String source, String reasonCode);
}
