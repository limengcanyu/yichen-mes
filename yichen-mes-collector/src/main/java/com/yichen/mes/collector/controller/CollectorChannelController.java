package com.yichen.mes.collector.controller;

import com.yichen.mes.collector.dto.ChannelProbeResult;
import com.yichen.mes.collector.dto.ChannelRequest;
import com.yichen.mes.collector.dto.ChannelView;
import com.yichen.mes.collector.dto.PointView;
import com.yichen.mes.collector.service.CollectorChannelService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 采集通道：MES 主动读 PLC（与设备推送是两条并存的路） */
@RestController
@RequestMapping("/api/v1/collector/channels")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('collector:device')")
public class CollectorChannelController {

    private final CollectorChannelService channelService;

    @GetMapping
    public Result<List<ChannelView>> list() {
        return Result.ok(channelService.listChannels());
    }

    @PostMapping
    public Result<ChannelView> create(@RequestBody ChannelRequest request) {
        return Result.ok(channelService.createChannel(request));
    }

    @PutMapping("/{id}")
    public Result<ChannelView> update(@PathVariable Long id, @RequestBody ChannelRequest request) {
        return Result.ok(channelService.updateChannel(id, request));
    }

    @DeleteMapping("/{id}")
    public Result<Void> remove(@PathVariable Long id) {
        channelService.removeChannel(id);
        return Result.ok();
    }

    /** 测试连接：只读，不产生信号 */
    @PostMapping("/{id}/test")
    public Result<ChannelProbeResult> test(@PathVariable Long id) {
        return Result.ok(channelService.test(id));
    }

    /** 立即采集一次：与定时任务同一条路径 */
    @PostMapping("/{id}/poll")
    public Result<ChannelProbeResult> poll(@PathVariable Long id) {
        return Result.ok(channelService.pollNow(id));
    }

    @GetMapping("/{id}/points")
    public Result<List<PointView>> points(@PathVariable Long id) {
        return Result.ok(channelService.listPoints(id));
    }
}
