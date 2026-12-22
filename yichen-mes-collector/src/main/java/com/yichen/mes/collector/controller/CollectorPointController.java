package com.yichen.mes.collector.controller;

import com.yichen.mes.collector.dto.PointRequest;
import com.yichen.mes.collector.dto.PointView;
import com.yichen.mes.collector.service.CollectorChannelService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** 采集点位 CRUD（挂在通道下） */
@RestController
@RequestMapping("/api/v1/collector/points")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('collector:device')")
public class CollectorPointController {

    private final CollectorChannelService channelService;

    @PostMapping
    public Result<PointView> create(@RequestBody PointRequest request) {
        return Result.ok(channelService.createPoint(request));
    }

    @PutMapping("/{id}")
    public Result<PointView> update(@PathVariable Long id, @RequestBody PointRequest request) {
        return Result.ok(channelService.updatePoint(id, request));
    }

    @DeleteMapping("/{id}")
    public Result<Void> remove(@PathVariable Long id) {
        channelService.removePoint(id);
        return Result.ok();
    }

    @PutMapping("/{id}/status")
    public Result<Void> changeStatus(@PathVariable Long id, @RequestParam String status) {
        channelService.changePointStatus(id, status);
        return Result.ok();
    }
}
