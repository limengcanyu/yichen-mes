package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.dto.CalendarPreview;
import com.yichen.mes.base.dto.ExceptionRequest;
import com.yichen.mes.base.dto.ExceptionView;
import com.yichen.mes.base.dto.ShiftRequest;
import com.yichen.mes.base.dto.ShiftView;
import com.yichen.mes.base.entity.Calendar;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 工作日历（APS 产能时间基准）
 *
 * <p>M36-A 加班次与日期例外：一天可以上几个班、哪天不上、周末加班半天。
 * 班次/例外是日历的子资源，权限沿用 {@code base:calendar}，不新开权限码。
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
        service.deleteCalendar(id);
        return Result.ok();
    }

    // ---------------------------------------------------------------- 班次

    @GetMapping("/{id}/shifts")
    public Result<List<ShiftView>> shifts(@PathVariable Long id) {
        return Result.ok(service.shifts(id));
    }

    /** 全量替换（界面上就是整表编辑）：空数组表示「不配班次，回到兜底单班」 */
    @PutMapping("/{id}/shifts")
    public Result<List<ShiftView>> saveShifts(@PathVariable Long id, @RequestBody List<ShiftRequest> requests) {
        return Result.ok(service.saveShifts(id, requests));
    }

    // ---------------------------------------------------------------- 例外

    @GetMapping("/{id}/exceptions")
    public Result<List<ExceptionView>> exceptions(
            @PathVariable Long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(service.exceptions(id, from, to));
    }

    @PostMapping("/{id}/exceptions")
    public Result<ExceptionView> saveException(@PathVariable Long id, @RequestBody ExceptionRequest request) {
        return Result.ok(service.saveException(id, request));
    }

    @DeleteMapping("/{id}/exceptions/{date}")
    public Result<Void> removeException(@PathVariable Long id,
                                        @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        service.removeException(id, date);
        return Result.ok();
    }

    // ---------------------------------------------------------------- 预览

    /** 从 from 起 days 天的真实班次区间；多班次配错时只有把区间画出来才看得见 */
    @GetMapping("/{id}/preview")
    public Result<CalendarPreview> preview(@PathVariable Long id,
                                           @RequestParam(required = false)
                                           @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                           @RequestParam(defaultValue = "14") int days) {
        return Result.ok(service.preview(id, from, days));
    }
}
