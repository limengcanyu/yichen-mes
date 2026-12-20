package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.RcpView;
import com.yichen.mes.execution.rcp.CapacityProfile;

import java.time.LocalDate;

/**
 * 粗能力计划（RCCP，M26）：净需求 + 已落单未排程工单 → 资源组（工位类型）× 日期的负荷。
 *
 * <p>只读，不落库。与 {@link ApsLoadService}（已排程的工位负荷）互补：
 * 两页取的是「同一工单的不同工序集合」，互不重叠。
 */
public interface RoughCutService {

    /**
     * @param from               起（含），为空取今天
     * @param to                 止（含），为空取 from + 13 天；跨度上限 62 天
     * @param onlyKey            true = 只算关键工序（{@code is_key_operation}）
     * @param includeUnscheduled true/null = 含「已落单未排程」工单；false = 只算 MRP 净需求
     */
    RcpView load(LocalDate from, LocalDate to, Boolean onlyKey, Boolean includeUnscheduled);

    /**
     * CTP 用的产能视图：同一份资源池 + 同一份「已落单未排程」负荷。
     *
     * <p>CTP 若把 MRP 净需求也算进基线，同一批需求会被压两次（净需求压一次 + 新单再压一次），
     * 承诺日系统偏悲观；而净需求本身会因新单落单而消失。所以这里刻意<b>只含 B 源</b>。
     */
    CapacityProfile capacityProfile(LocalDate from, LocalDate to);
}
