package com.yichen.mes.openapi.masterdata;

import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 主数据同步入口：查询走 base 模块的 MaterialController，这里只管同步与状态。
 */
@RestController
@RequestMapping("/api/v1/base/materials/sync")
@RequiredArgsConstructor
public class MasterDataSyncController {

    private final MaterialSyncService syncService;

    /** 手动增量同步（首次即全量） */
    @PostMapping
    public Result<MaterialSyncResult> sync() {
        return Result.ok(syncService.syncOnce());
    }

    /** 上次同步结果（进程内内存状态，重启清空） */
    @GetMapping("/status")
    public Result<MaterialSyncResult> status() {
        return Result.ok(syncService.getLastResult());
    }
}
