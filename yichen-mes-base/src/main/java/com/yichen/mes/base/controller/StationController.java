package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.service.StationService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 工位管理
 */
@RestController
@RequestMapping("/api/v1/base/stations")
@RequiredArgsConstructor
public class StationController {

    private final StationService service;

    /** 并行产能上限：只是防手误（把件数当并行度填） */
    private static final int MAX_CAPACITY = 99;

    @GetMapping
    public Result<IPage<Station>> list(@RequestParam(defaultValue = "1") long pageNum,
                                      @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.page(new Page<>(pageNum, pageSize)));
    }

    @GetMapping("/{id}")
    public Result<Station> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    @PostMapping
    public Result<Station> create(@RequestBody Station entity) {
        if (entity.getCode() == null || entity.getCode().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "编码不能为空");
        }
        entity.setId(null);
        if (entity.getStatus() == null) {
            entity.setStatus("ENABLED");
        }
        entity.setCapacity(normalizeCapacity(entity.getCapacity()));
        service.save(entity);
        return Result.ok(entity);
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody Station entity) {
        entity.setId(id);
        entity.setCode(null); // 编码创建后不允许修改
        // 并行产能：null = 不修改（留着原值），传值必须合法；清空想回串行请显式传 1
        if (entity.getCapacity() != null) {
            entity.setCapacity(normalizeCapacity(entity.getCapacity()));
        }
        // calendarId 是全量替换语义（null = 解绑），清空的具体处理在 StationService.updateStation
        service.updateStation(entity);
        return Result.ok();
    }

    /** 并行产能归一：缺省 1（串行）；0/负数会让折算除零，上限挡手误 */
    private Integer normalizeCapacity(Integer capacity) {
        if (capacity == null) {
            return 1;
        }
        if (capacity < 1 || capacity > MAX_CAPACITY) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "并行产能必须在 1 ~ " + MAX_CAPACITY + " 之间，当前 " + capacity + "（1 = 串行）");
        }
        return capacity;
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        service.removeById(id);
        return Result.ok();
    }
}
