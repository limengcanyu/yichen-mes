package com.yichen.mes.execution.statemachine;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;

import java.util.Map;
import java.util.Set;

/**
 * 状态机白名单（与 docs/state-machine.md 对齐，文档与代码不一致时以代码为准并修正文档）。
 * 一期简化说明：
 * - REOPENED（返工重开）与 SKIPPED（跳过）依赖质量闭环（M4），一期未启用；
 * - 物料齐套守卫依赖 ERP 库存模块（二期），下达时默认通过。
 */
public final class States {

    private States() {
    }

    /** 工单状态迁移白名单 */
    public static final Map<String, Set<String>> WORK_ORDER = Map.of(
            "CREATED", Set.of("SCHEDULED", "CANCELED"),
            "SCHEDULED", Set.of("RELEASED", "CANCELED"),
            "RELEASED", Set.of("IN_PROGRESS", "ON_HOLD"),
            "IN_PROGRESS", Set.of("ON_HOLD", "COMPLETED"),
            "ON_HOLD", Set.of("IN_PROGRESS", "CANCELED"),
            "COMPLETED", Set.of("CLOSED"),
            "CANCELED", Set.of(),
            "CLOSED", Set.of());

    /** 工序任务状态迁移白名单 */
    public static final Map<String, Set<String>> OPERATION_TASK = Map.of(
            "PENDING", Set.of("DISPATCHED", "CANCELED"),
            "DISPATCHED", Set.of("IN_PROGRESS", "CANCELED"),
            "IN_PROGRESS", Set.of("PAUSED", "COMPLETED"),
            "PAUSED", Set.of("IN_PROGRESS"),
            "COMPLETED", Set.of(),
            "SKIPPED", Set.of(),
            "CANCELED", Set.of());

    /** 报工单状态迁移白名单 */
    public static final Map<String, Set<String>> WORK_REPORT = Map.of(
            "DRAFT", Set.of("CONFIRMED"),
            "CONFIRMED", Set.of("REVERSED"),
            "REVERSED", Set.of());

    /** 检验单状态迁移白名单 */
    public static final Map<String, Set<String>> INSPECTION_ORDER = Map.of(
            "CREATED", Set.of("IN_PROGRESS"),
            "IN_PROGRESS", Set.of("COMPLETED"),
            "COMPLETED", Set.of("CONFIRMED"),
            "CONFIRMED", Set.of("REINSPECTING"),
            "REINSPECTING", Set.of("CONFIRMED"));

    /** NCR 状态迁移白名单 */
    public static final Map<String, Set<String>> NCR = Map.of(
            "OPEN", Set.of("REVIEWING"),
            "REVIEWING", Set.of("PROCESSING", "OPEN"),
            "PROCESSING", Set.of("CLOSED"),
            "CLOSED", Set.of());

    /** 批次状态迁移白名单（与 docs/state-machine.md 对齐） */
    public static final Map<String, Set<String>> BATCH = Map.of(
            // M123：停用（VOID）是「ERP 无此批号桶」的收口终态，只能从还有量的三种状态进入
            "AVAILABLE", Set.of("LOCKED", "EXPIRED", "CONSUMED", "VOID"),
            "LOCKED", Set.of("AVAILABLE", "CONSUMED", "VOID"),
            // 红冲回补：批次数量复原后要能重新投料，否则数量不为 0 却是终态
            "CONSUMED", Set.of("AVAILABLE", "VOID"),
            "EXPIRED", Set.of("VOID"),
            // 停用是终态：不再参与分配，也不允许被任何同步改回
            "VOID", Set.of());

    /** 领料发料单状态迁移白名单 */
    public static final Map<String, Set<String>> MATERIAL_ISSUE = Map.of(
            "DRAFT", Set.of("ISSUED", "CANCELED"),
            "ISSUED", Set.of("REVERSED"),
            "CANCELED", Set.of(),
            "REVERSED", Set.of());

    /** 生产报废单状态迁移白名单（M20）：一次过账，只有冲销一个出口（对标 SAP 552） */
    public static final Map<String, Set<String>> MATERIAL_SCRAP = Map.of(
            "SCRAPPED", Set.of("REVERSED"),
            "REVERSED", Set.of());

    /**
     * 异常事件 / 安灯呼叫状态迁移白名单。
     * M32：OPEN 可直达 CLOSED（误报不必先点「处理中」）；ESCALATED 是超时未响应的持久状态，
     * 之后仍可被认领（PROCESSING）或直接关闭。
     */
    public static final Map<String, Set<String>> EXCEPTION_EVENT = Map.of(
            "OPEN", Set.of("PROCESSING", "ESCALATED", "CLOSED"),
            "PROCESSING", Set.of("CLOSED"),
            "ESCALATED", Set.of("PROCESSING", "CLOSED"),
            "CLOSED", Set.of());

    /**
     * 校验状态迁移是否在白名单内，非法迁移抛业务异常。
     * 幂等：from == to 视为重复请求，直接放行（上层返回当前状态）。
     */
    public static void assertTransition(Map<String, Set<String>> table, String entity,
                                        String from, String to) {
        if (from.equals(to)) {
            return;
        }
        Set<String> allowed = table.getOrDefault(from, Set.of());
        if (!allowed.contains(to)) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    entity + " 不允许从 " + from + " 迁移到 " + to);
        }
    }
}
