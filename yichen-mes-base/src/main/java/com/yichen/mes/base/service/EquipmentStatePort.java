package com.yichen.mes.base.service;

import java.time.LocalDateTime;

/**
 * 写设备状态区间的出口（SPI，M38）。
 *
 * <p>区间维护的**唯一实现**在 collector 的 {@code StateSpanService}（采集 STATE 信号与人工动作共用一套
 * 「关旧开新」逻辑，否则采集算出的区间和保养写下的区间会互相打架）。
 * base 只定义接口，collector 实现（依赖方向 collector → base 不破，与 {@link CalendarSlotPort} 同款）。
 *
 * <p>base 侧用 {@code ObjectProvider<EquipmentStatePort>} 取实现：拿不到实现时（如只跑 base 的单测）
 * 保养任务照样能建能完成，只是不落设备区间——不让「有没有采集模块」决定业务能不能做。
 */
public interface EquipmentStatePort {

    /**
     * 应用一次设备状态（关旧区间、开新区间；同状态重复应用不新开）。
     *
     * @param source     区间来源：SIGNAL=采集上报 / MAINT=保养任务（M38）
     * @param reasonCode 停机原因（仅 state=DOWN 或 MAINTENANCE 时有值，如 PM）
     */
    void applyState(Long equipmentId, String state, LocalDateTime at, String source, String reasonCode);
}
