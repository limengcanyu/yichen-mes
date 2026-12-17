package com.yichen.mes.execution.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.MaterialScrapDetail;
import com.yichen.mes.execution.dto.MaterialScrapRequest;
import com.yichen.mes.execution.entity.MaterialScrap;
import com.yichen.mes.execution.entity.ScrapReasons;
import com.yichen.mes.execution.service.MaterialScrapService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 生产报废接口（M20）：按领料行报废，一次过账，只记账不动库存 */
@RestController
@RequestMapping("/api/v1/execution")
@RequiredArgsConstructor
public class MaterialScrapController {

    private final MaterialScrapService service;

    /** 报废过账 */
    @PostMapping("/issues/{issueId}/scraps")
    public Result<MaterialScrapDetail> post(@PathVariable Long issueId,
                                            @RequestBody MaterialScrapRequest request) {
        return Result.ok(service.post(issueId, request));
    }

    /** 某张领料单的报废记录 */
    @GetMapping("/issues/{issueId}/scraps")
    public Result<List<MaterialScrap>> byIssue(@PathVariable Long issueId) {
        return Result.ok(service.listByIssue(issueId));
    }

    /** 报废原因字典：前端下拉直接用，码表只在后端维护一份 */
    @GetMapping("/scrap-reasons")
    public Result<List<Map<String, String>>> scrapReasons() {
        return Result.ok(ScrapReasons.options());
    }

    @GetMapping("/scraps/{id}")
    public Result<MaterialScrapDetail> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }

    /** 报废冲销（对标 SAP 552）：置已冲销并减回已报废数量 */
    @PostMapping("/scraps/{id}/reverse")
    public Result<MaterialScrapDetail> reverse(@PathVariable Long id) {
        return Result.ok(service.reverse(id));
    }
}
