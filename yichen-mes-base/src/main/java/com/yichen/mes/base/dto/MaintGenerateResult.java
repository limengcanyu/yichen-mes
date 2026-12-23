package com.yichen.mes.base.dto;

import java.time.LocalDate;
import java.util.List;

/**
 * M42 批量生成保养任务的结果（手动按钮与定时任务共用）。
 *
 * <p>恒等式（前端与测试都按它校验）：
 * {@code generated + reused + notDue + disabled + noAuto + failures.size() == scanned}。
 * 拆这么细而不是「成功 N / 失败 M」，是因为用户看到「跳过 12 个」一定要能问出「为什么跳过」——
 * 未到期、计划停用、没开自动生成是三件完全不同的事，合并成一个数字就永远答不出来（AGENTS 坑 137 的同型问题）。
 */
public record MaintGenerateResult(
        LocalDate today,
        int scanned,
        int generated,
        int reused,
        int notDue,
        int disabled,
        int noAuto,
        List<Failure> failures) {

    /** 单条计划失败：带计划 id 与名字，页面能直接指出是哪一条 */
    public record Failure(Long planId, String planName, String reason) {
    }
}
