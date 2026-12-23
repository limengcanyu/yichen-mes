package com.yichen.mes.collector.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.collector.entity.DevStateSpan;
import com.yichen.mes.collector.mapper.DevStateSpanMapper;
import com.yichen.mes.collector.service.StateSpanService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class StateSpanServiceImpl implements StateSpanService {

    private final DevStateSpanMapper spanMapper;

    @Override
    public List<DevStateSpan> apply(Long equipmentId, String state, LocalDateTime at,
                                    String source, String reasonCode) {
        List<DevStateSpan> touched = new ArrayList<>();
        if (equipmentId == null || state == null) {
            return touched;
        }
        DevStateSpan open = spanMapper.selectOne(Wrappers.<DevStateSpan>lambdaQuery()
                .eq(DevStateSpan::getEquipmentId, equipmentId)
                .isNull(DevStateSpan::getEndTime)
                .orderByDesc(DevStateSpan::getStartTime)
                .last("limit 1"));

        if (open != null && state.equals(open.getState())) {
            // 同状态重复上报：区间本来就是开放的，什么都不用做
            return touched;
        }
        if (open != null) {
            // end_time 由 null 改成具体时刻，updateById 不会跳过
            open.setEndTime(at);
            spanMapper.updateById(open);
            touched.add(open);
        }
        DevStateSpan span = new DevStateSpan();
        span.setEquipmentId(equipmentId);
        span.setState(state);
        span.setStartTime(at);
        // 来源/原因由调用方决定：采集=SIGNAL（无原因），保养任务=MAINT + PM（M38）
        span.setSource(source == null ? "SIGNAL" : source);
        span.setReasonCode(reasonCode);
        span.setStatus("OPEN");
        spanMapper.insert(span);
        touched.add(span);
        return touched;
    }
}
