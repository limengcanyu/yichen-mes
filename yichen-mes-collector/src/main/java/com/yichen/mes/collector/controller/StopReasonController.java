package com.yichen.mes.collector.controller;

import com.yichen.mes.collector.dto.StopReasonRequest;
import com.yichen.mes.collector.dto.StopReasonView;
import com.yichen.mes.collector.service.StopReasonService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 停机原因主数据（M35）：帕累托与损失瀑布的分类依据 */
@RestController
@RequestMapping("/api/v1/collector/stop-reasons")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('collector:stop-reason')")
public class StopReasonController {

    private final StopReasonService stopReasonService;

    @GetMapping
    public Result<List<StopReasonView>> list(
            @RequestParam(defaultValue = "false") boolean includeDisabled) {
        return Result.ok(stopReasonService.list(includeDisabled));
    }

    @PostMapping
    public Result<StopReasonView> create(@RequestBody StopReasonRequest request) {
        return Result.ok(stopReasonService.create(request));
    }

    @PutMapping("/{id}")
    public Result<StopReasonView> update(@PathVariable Long id,
                                         @RequestBody StopReasonRequest request) {
        return Result.ok(stopReasonService.update(id, request));
    }

    @DeleteMapping("/{id}")
    public Result<Void> remove(@PathVariable Long id) {
        stopReasonService.remove(id);
        return Result.ok();
    }
}
