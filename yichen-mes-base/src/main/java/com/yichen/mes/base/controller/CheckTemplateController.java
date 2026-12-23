package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.base.entity.CheckTemplate;
import com.yichen.mes.base.entity.CheckSheet;
import com.yichen.mes.base.service.CheckSheetService;
import com.yichen.mes.base.service.CheckTemplateService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 设备点检模板（M39）：模板 + 项目整单维护；从模板生成点检单也挂在这里。
 *
 * <p>权限按 MES 约定走菜单与路由（{@code base:maint}，与保养同域），base 模块不加方法级鉴权。
 */
@RestController
@RequestMapping("/api/v1/base/check-templates")
@RequiredArgsConstructor
public class CheckTemplateController {

    private final CheckTemplateService templateService;
    private final CheckSheetService sheetService;

    @GetMapping
    public Result<IPage<CheckTemplate>> list(@RequestParam(defaultValue = "1") long pageNum,
                                             @RequestParam(defaultValue = "20") long pageSize,
                                             @RequestParam(required = false) Long equipmentId,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) String keyword) {
        return Result.ok(templateService.page(pageNum, pageSize, equipmentId, status, keyword));
    }

    /** 某设备启用中的模板（生成点检单时选模板用） */
    @GetMapping("/enabled")
    public Result<List<CheckTemplate>> enabled(@RequestParam Long equipmentId) {
        return Result.ok(templateService.enabledList(equipmentId));
    }

    @GetMapping("/{id}")
    public Result<CheckTemplate> get(@PathVariable Long id) {
        return Result.ok(templateService.detail(id));
    }

    @PostMapping
    public Result<CheckTemplate> create(@RequestBody CheckTemplate template) {
        return Result.ok(templateService.create(template));
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody CheckTemplate template) {
        templateService.update(id, template);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        templateService.delete(id);
        return Result.ok();
    }

    /**
     * 按模板生成点检单（项目快照进结果行）。
     *
     * <p>body 可空：{@code {"checkDate":"2026-12-23","shiftCode":"08:00"}}，日期默认今天、班次默认取模板默认值。
     */
    @PostMapping("/{id}/sheets")
    public Result<CheckSheet> generate(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body) {
        String date = body == null ? null : body.get("checkDate");
        String shift = body == null ? null : body.get("shiftCode");
        return Result.ok(sheetService.generate(id, date == null || date.isBlank() ? null : LocalDate.parse(date), shift));
    }
}
