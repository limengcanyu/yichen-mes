package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.service.MaterialService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 物料主数据（只读）：数据由 ERP 同步任务写入，这里只提供查询。
 * 同步入口在 yichen-mes-openapi 的 MasterDataSyncController。
 */
@RestController
@RequestMapping("/api/v1/base/materials")
@RequiredArgsConstructor
public class MaterialController {

    private final MaterialService service;

    @GetMapping
    public Result<IPage<Material>> list(@RequestParam(required = false) String keyword,
                                        @RequestParam(defaultValue = "1") long pageNum,
                                        @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.search(keyword, pageNum, pageSize));
    }
}
