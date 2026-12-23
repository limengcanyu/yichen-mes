package com.yichen.mes.collector.service.impl;

import com.yichen.mes.base.service.EquipmentStatePort;
import com.yichen.mes.collector.service.StateSpanService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * {@link EquipmentStatePort} 的 collector 侧实现（M38）。
 *
 * <p>只做转调，区间逻辑仍然只有 {@link StateSpanService} 一份——
 * 采集信号与保养任务共用一个「关旧开新」入口，才不会互相抢 {@code uk_dev_state_span_open}。
 */
@Component
@RequiredArgsConstructor
public class EquipmentStateAdapter implements EquipmentStatePort {

    private final StateSpanService stateSpanService;

    @Override
    public void applyState(Long equipmentId, String state, LocalDateTime at, String source, String reasonCode) {
        stateSpanService.apply(equipmentId, state, at, source, reasonCode);
    }
}
