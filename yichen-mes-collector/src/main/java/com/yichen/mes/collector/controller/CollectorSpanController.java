package com.yichen.mes.collector.controller;

import com.yichen.mes.collector.dto.SpanReasonRequest;
import com.yichen.mes.collector.dto.UnclassifiedSpanView;
import com.yichen.mes.collector.service.StopReasonService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 设备状态区间（M35）：补停机原因 + 未分类列表。
 * 补录属于设备域操作，复用 collector:device 权限。
 */
@RestController
@RequestMapping("/api/v1/collector/spans")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('collector:device')")
public class CollectorSpanController {

    private final StopReasonService stopReasonService;

    /** 给停机区间补原因；不改区间的开始/结束时间 */
    @PutMapping("/{id}/reason")
    public Result<Void> assignReason(@PathVariable Long id, @RequestBody SpanReasonRequest request) {
        stopReasonService.assignReason(id, request == null ? null : request.getReasonCode());
        return Result.ok();
    }

    /** 未分类的停机区间（默认最近 7 天 50 条） */
    @GetMapping("/unclassified")
    public Result<List<UnclassifiedSpanView>> unclassified(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(defaultValue = "50") int limit) {
        return Result.ok(stopReasonService.unclassified(from, to, limit));
    }
}
