package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.base.dto.CheckResultInput;
import com.yichen.mes.base.entity.CheckSheet;
import com.yichen.mes.base.service.CheckSheetService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 设备点检单（M39）：录结果 → 提交 → NG 转维修任务。生成入口在模板控制器（{@code POST /check-templates/{id}/sheets}）。
 */
@RestController
@RequestMapping("/api/v1/base/check-sheets")
@RequiredArgsConstructor
public class CheckSheetController {

    private final CheckSheetService sheetService;

    /**
     * @param only {@code NG_UNHANDLED} = 只看已提交、有 NG、且还有 NG 行没转维修任务的单
     */
    @GetMapping
    public Result<IPage<CheckSheet>> list(@RequestParam(defaultValue = "1") long pageNum,
                                          @RequestParam(defaultValue = "20") long pageSize,
                                          @RequestParam(required = false) String status,
                                          @RequestParam(required = false) Long equipmentId,
                                          @RequestParam(required = false) String only) {
        return Result.ok(sheetService.page(pageNum, pageSize, status, equipmentId, only));
    }

    @GetMapping("/{id}")
    public Result<CheckSheet> get(@PathVariable Long id) {
        return Result.ok(sheetService.detail(id));
    }

    /** 保存结果（仅草稿）：只改 result / remark */
    @PutMapping("/{id}/results")
    public Result<Void> saveResults(@PathVariable Long id, @RequestBody List<CheckResultInput> rows) {
        sheetService.saveResults(id, rows);
        return Result.ok();
    }

    /** 提交：必检项必须已填、NG 必须写备注 */
    @PostMapping("/{id}/submit")
    public Result<Void> submit(@PathVariable Long id) {
        sheetService.submit(id);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        sheetService.delete(id);
        return Result.ok();
    }

    /** 异常项转维修任务（M38 CORRECTIVE），返回任务 id；重复转同一行会被拒 */
    @PostMapping("/{id}/results/{resultId}/task")
    public Result<Long> convert(@PathVariable Long id, @PathVariable Long resultId) {
        return Result.ok(sheetService.convertToTask(id, resultId));
    }
}
