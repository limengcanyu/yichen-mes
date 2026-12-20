package com.yichen.mes.execution.rcp;

import java.time.LocalDate;

/**
 * 产能视图：给 CTP 用的「名义产能 − 已落单未排程负荷」。
 *
 * <p>由 {@code RoughCutServiceImpl#capacityProfile} 产出，与 RCCP 共用同一份资源池
 * （工位类型分组、每台工位日历 × 并行度），也共用同一份 B 源负荷。
 * 两个页面各写一套产能口径，迟早出现「RCCP 说这天满、CTP 却往里塞」。
 *
 * <p>只读快照：同一次请求内多次查询不应重复查库，实现方需自带缓存。
 */
public interface CapacityProfile {

    /** 该资源组是否存在可用工位（停用/故障/维修中的不算，无 station_type 的不构成资源组） */
    boolean hasStation(String stationType);

    /** 名义产能：该日该组所有可用工位的（日历分钟 × 并行度）之和；非工作日为 0 */
    long capacity(String stationType, LocalDate date);

    /** 已占负荷：已落单未排程工单在该格占用的分钟（不含 MRP 净需求） */
    long load(String stationType, LocalDate date);

    /** 剩余可用分钟 = max(0, 名义产能 − 已占负荷) */
    default long remaining(String stationType, LocalDate date) {
        return Math.max(0L, capacity(stationType, date) - load(stationType, date));
    }
}
