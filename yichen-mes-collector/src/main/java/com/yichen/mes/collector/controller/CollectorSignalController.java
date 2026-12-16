package com.yichen.mes.collector.controller;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.collector.dto.SignalBatchRequest;
import com.yichen.mes.collector.dto.SignalResult;
import com.yichen.mes.collector.entity.CollectorDevice;
import com.yichen.mes.collector.entity.DevCounter;
import com.yichen.mes.collector.entity.DevSignal;
import com.yichen.mes.collector.mapper.DevCounterMapper;
import com.yichen.mes.collector.mapper.DevSignalMapper;
import com.yichen.mes.collector.security.CollectorAuthFilter;
import com.yichen.mes.collector.service.CollectorSignalService;
import com.yichen.mes.common.Result;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 采集信号入口（设备 HMAC 链）+ 管理端信号查询 */
@RestController
@RequiredArgsConstructor
public class CollectorSignalController {

    private final CollectorSignalService signalService;
    private final DevSignalMapper signalMapper;
    private final DevCounterMapper counterMapper;

    /** 设备推送信号 */
    @PostMapping("/api/v1/openapi/collector/signals")
    public Result<List<SignalResult>> push(@RequestBody SignalBatchRequest request, HttpServletRequest http) {
        CollectorDevice device = (CollectorDevice) http.getAttribute(CollectorAuthFilter.ATTR_DEVICE);
        return Result.ok(signalService.ingest(device, request));
    }

    /** 管理端：最近信号流水（可按设备/状态过滤） */
    @GetMapping("/api/v1/collector/signals")
    public Result<List<DevSignal>> list(@RequestParam(required = false) Long deviceId,
                                        @RequestParam(required = false) String processStatus,
                                        @RequestParam(defaultValue = "100") int limit) {
        return Result.ok(signalMapper.selectList(Wrappers.<DevSignal>lambdaQuery()
                .eq(deviceId != null, DevSignal::getDeviceId, deviceId)
                .eq(processStatus != null && !processStatus.isBlank(),
                        DevSignal::getProcessStatus, processStatus)
                .orderByDesc(DevSignal::getId)
                .last("limit " + Math.min(Math.max(limit, 1), 500))));
    }

    /** 管理端：当前待报桶（实时看设备攒了多少没报） */
    @GetMapping("/api/v1/collector/counters")
    public Result<List<DevCounter>> counters() {
        return Result.ok(counterMapper.selectList(Wrappers.<DevCounter>lambdaQuery()
                .orderByDesc(DevCounter::getId)
                .last("limit 200")));
    }
}
