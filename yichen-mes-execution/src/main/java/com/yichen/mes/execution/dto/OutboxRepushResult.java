package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 一键重推死信回执（M110）。
 *
 * <p>核心原则：**不信任投递返回值，推完回查事件现状**。投递器返回「处理了 2 条」不等于
 * 「成功了 2 条」，对方仍然拒绝时要能从 stillDead / samples 里看出原因（M108 的
 * 「接口说清零、页面还是 7 行」就是只信了动作、没回查结果）。
 */
@Data
public class OutboxRepushResult {

    /** 本轮实际取到并尝试处理的事件数（≤ limit） */
    private int matched;

    /** 实际重置为 NEW 的条数（状态不允许的计入 skipped） */
    private int reset;

    /** 本轮投递处理条数；-1 = 没有投递器实现，只重置未投递（等调度器下一轮） */
    private int dispatched;

    /** 投递后仍为 DEAD 的条数（= 推了但对方仍拒） */
    private int stillDead;

    /** 投递后为 FAILED 的条数（可重试失败，退避后会再推） */
    private int stillFailed;

    /** 状态不允许重投（期间已被别人推成 SENT 等）或无消费者的主题，跳过的条数 */
    private int skipped;

    /** 命中数超过 limit */
    private boolean truncated;

    /** 本次涉及的主题（去重） */
    private List<String> topics = new ArrayList<>();

    /** 仍失败的前 3 条样本，带单号与原因 */
    private List<Sample> samples = new ArrayList<>();

    @Data
    public static class Sample {
        private Long id;
        private String topic;
        private String docNo;
        private String lastError;
    }
}
