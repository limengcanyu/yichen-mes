package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.Calendar;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 工作日历（APS 产能时间基准）
 */
@RestController
@RequestMapping("/api/v1/base/calendars")
@RequiredArgsConstructor
public class CalendarController {

    private final CalendarService service;

    @GetMapping
    public Result<IPage<Calendar>> list(@RequestParam(defaultValue = "1") long pageNum,
                                        @RequestParam(defaultValue = "20") long pageSize) {
        // 分页返回：前端 CrudList 统一按 {records,total} 渲染，返回裸数组会显示「暂无数据 / 共 NaN 条」
        return Result.ok(service.page(new Page<>(pageNum, pageSize),
                Wrappers.<Calendar>lambdaQuery()
                        .orderByDesc(Calendar::getIsDefault)
                        .orderByAsc(Calendar::getId)));
    }

    @PostMapping
    public Result<Calendar> create(@RequestBody Calendar entity) {
        if (entity.getCode() == null || entity.getCode().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "编码不能为空");
        }
        entity.setId(null);
        return Result.ok(service.saveCalendar(entity));
    }

    @PutMapping("/{id}")
    public Result<Calendar> update(@PathVariable Long id, @RequestBody Calendar entity) {
        entity.setId(id);
        entity.setCode(null); // 编码创建后不允许修改
        return Result.ok(service.saveCalendar(entity));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        service.removeById(id);
        return Result.ok();
    }
}
