package com.yichen.mes.execution.stock;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 采购在途按到货日分档端口（M24-F）。
 *
 * <p>为什么不给 {@link MaterialInTransitPort} 加方法：那个端口被「需求汇总页」共用，它只需要汇总数；
 * 加方法会逼它实现一份无意义的分桶，或者留一个抛异常的默认实现（拿异常当流程控制）。
 * 独立端口 + {@code ObjectProvider} 可选注入，未接 ERP 的环境天然没有 bean，走既有汇总路径。
 *
 * <p>与汇总端口同一约定：<b>没有在途返回空 list，查不到抛异常</b>，
 * 调用方必须把「查不到」与「确实没有」分开（查不到要标记，绝不当 0）。
 */
public interface MaterialInTransitDatedPort {

    /** @return 按 (物料, 到货日) 的在途桶；{@code dueDate} 为 null 表示未指定交期 */
    List<InTransitBucket> inTransitBuckets(List<Long> materialIds);

    /**
     * 一笔按日期分档的采购在途。
     *
     * @param dueDate null = 未指定交期（历史 PO/PR、手工急件）；调用方必须把它归「无日期供给」，不能当无限远
     */
    record InTransitBucket(Long materialId, LocalDate dueDate, BigDecimal qty) {
    }
}
