package com.yichen.mes.collector.controller;

import com.yichen.mes.collector.dto.CollectorDeviceRequest;
import com.yichen.mes.collector.dto.DeviceWithSecret;
import com.yichen.mes.collector.entity.CollectorDevice;
import com.yichen.mes.collector.service.CollectorDeviceService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 设备接入管理（走 JWT 主链） */
@RestController
@RequestMapping("/api/v1/collector/devices")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('collector:device')")
public class CollectorDeviceController {

    private final CollectorDeviceService deviceService;

    @GetMapping
    public Result<List<CollectorDevice>> list() {
        return Result.ok(deviceService.listMine());
    }

    @PostMapping
    public Result<DeviceWithSecret> create(@RequestBody CollectorDeviceRequest request) {
        return Result.ok(deviceService.create(request));
    }

    @PutMapping("/{id}")
    public Result<CollectorDevice> update(@PathVariable Long id, @RequestBody CollectorDeviceRequest request) {
        return Result.ok(deviceService.update(id, request));
    }

    @PostMapping("/{id}/reset-secret")
    public Result<DeviceWithSecret> resetSecret(@PathVariable Long id) {
        return Result.ok(deviceService.resetSecret(id));
    }

    @PutMapping("/{id}/status")
    public Result<Void> changeStatus(@PathVariable Long id, @RequestParam String status) {
        deviceService.changeStatus(id, status);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> remove(@PathVariable Long id) {
        deviceService.remove(id);
        return Result.ok();
    }
}
