package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 缺口一键重推 DEAD 事件的结果（M108）。
 * 口径见 docs/cost-gap-repush-design.md §4：{@code dispatched} 是「本轮投递成功的全部事件数」，
 * 不限于本次重置的那几条——{@code OutboxDispatcher#dispatchOnce} 会顺带投掉别的 pending。
 */
@Data
public class CostGapRepushResult {

    /** 本次处理的单号数（显式传入或从台账取的 DEAD 单号） */
    private int requestedDocs;

    /** 单号超过上限（50）被截断 */
    private boolean truncated;

    /** 实际从 FAILED/DEAD 重置为 NEW 的事件条数 */
    private int eventsReset;

    /** 命中单号但状态不是 FAILED/DEAD（或事件不存在）而被跳过的事件数 */
    private int eventsSkipped;

    /** 重置后同步触发一轮投递，本轮成功投递的条数（ERP 集成关闭时为 0） */
    private int dispatched;

    /** 台账里有缺口、但 sys_outbox 里没有 MATERIAL_ISSUED 事件的单号——这些只能人工处理 */
    private List<String> docsWithoutEvent = new ArrayList<>();

    /** 重推并投递后剩余的缺口行数 */
    private long gapLinesAfter;
}
