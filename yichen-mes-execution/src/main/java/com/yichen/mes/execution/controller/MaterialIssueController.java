package com.yichen.mes.execution.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.service.MaterialIssueService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 领料发料接口，路径 /api/v1/execution/issues */
@RestController
@RequestMapping("/api/v1/execution/issues")
@RequiredArgsConstructor
public class MaterialIssueController {

    private final MaterialIssueService service;

    @GetMapping
    public Result<IPage<MaterialIssue>> list(@RequestParam(defaultValue = "1") long pageNum,
                                             @RequestParam(defaultValue = "20") long pageSize,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) String keyword,
                                             @RequestParam(required = false) String issueType) {
        return Result.ok(service.page(pageNum, pageSize, status, keyword, issueType));
    }

    @GetMapping("/{id}")
    public Result<MaterialIssueDetail> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }

    @PostMapping
    public Result<MaterialIssueDetail> create(@RequestBody MaterialIssueCreateRequest request) {
        // 来源只能由服务端决定：页面开单一律手工，倒冲单由 BackflushService 内部指定
        request.setIssueType("MANUAL");
        request.setSourceTaskId(null);
        return Result.ok(service.create(request));
    }

    @PutMapping("/{id}")
    public Result<MaterialIssueDetail> update(@PathVariable Long id,
                                              @RequestBody MaterialIssueCreateRequest request) {
        return Result.ok(service.update(id, request));
    }

    /** 发料确认：扣批次、写谱系边、写 ERP 出库事件 */
    @PostMapping("/{id}/issue")
    public Result<Void> issue(@PathVariable Long id) {
        service.issue(id);
        return Result.ok();
    }

    @PostMapping("/{id}/cancel")
    public Result<Void> cancel(@PathVariable Long id) {
        service.cancel(id);
        return Result.ok();
    }

    /**
     * 红冲（退料）：回补批次、写 RETURN 谱系；M122 起自动判定要不要通知 ERP
     * （原发料未过账的单只做本地红冲，回执里 erpNotified=false 并在 reason 说明）。
     */
    @PostMapping("/{id}/reverse")
    public Result<com.yichen.mes.execution.dto.MaterialIssueReverseResult> reverse(@PathVariable Long id) {
        return Result.ok(service.reverse(id));
    }
}
