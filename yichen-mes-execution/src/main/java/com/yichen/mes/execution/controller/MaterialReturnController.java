package com.yichen.mes.execution.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.MaterialReturnDetail;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.entity.MaterialReturn;
import com.yichen.mes.execution.entity.ReturnReasons;
import com.yichen.mes.execution.service.MaterialReturnService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 部分退料接口：按领料行退数量，一次过账 */
@RestController
@RequestMapping("/api/v1/execution")
@RequiredArgsConstructor
public class MaterialReturnController {

    private final MaterialReturnService service;

    /** 退料：对指定领料单按行退 */
    @PostMapping("/issues/{issueId}/returns")
    public Result<MaterialReturnDetail> post(@PathVariable Long issueId,
                                             @RequestBody MaterialReturnRequest request) {
        return Result.ok(service.post(issueId, request));
    }

    /** 某张领料单的退料记录 */
    @GetMapping("/issues/{issueId}/returns")
    public Result<List<MaterialReturn>> byIssue(@PathVariable Long issueId) {
        return Result.ok(service.listByIssue(issueId));
    }

    /** 退料原因字典（M19）：前端下拉直接用，避免前后端各写一份 */
    @GetMapping("/return-reasons")
    public Result<List<Map<String, String>>> returnReasons() {
        return Result.ok(ReturnReasons.options());
    }

    @GetMapping("/returns")
    public Result<IPage<MaterialReturn>> list(@RequestParam(defaultValue = "1") long pageNum,
                                              @RequestParam(defaultValue = "20") long pageSize,
                                              @RequestParam(required = false) String keyword) {
        return Result.ok(service.page(pageNum, pageSize, keyword));
    }

    @GetMapping("/returns/{id}")
    public Result<MaterialReturnDetail> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }
}
