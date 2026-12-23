package com.yichen.mes.base.service;

import com.yichen.mes.base.dto.MaintGenerateResult;

import java.time.LocalDate;

/**
 * M42 保养计划到期自动生成任务：定时任务与页面「立即按计划生成」共用一条路径。
 */
public interface MaintPlanAutoService {

    /**
     * 按 {@code today} 生成当前租户所有已进入「到期待生成」窗口的计划任务。
     *
     * @param today 判定基准日（接口允许显式传，便于验收与补跑；job 传服务器当天）
     */
    MaintGenerateResult generateDue(LocalDate today);
}
