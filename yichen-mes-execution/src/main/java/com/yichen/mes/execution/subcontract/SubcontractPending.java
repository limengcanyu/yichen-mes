package com.yichen.mes.execution.subcontract;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 委外组件「还可发 / 还可退」的双索引快照（M121）。
 *
 * <p>为什么要两份 key：ERP 的组件行只有 {@code materialId} 是 ERP 自己的编号，
 * 而 MES 页面的领料明细是按 BOM 带出来的 <b>MES</b> materialId（M118/M120 反复踩过「两套 id 不同源」）。
 * 只有物料编码两边同源，所以调用方按 id 查不到时必须能按编码再查一次。</p>
 */
public record SubcontractPending(Map<Long, BigDecimal> byId, Map<String, BigDecimal> byCode) {

    public static final SubcontractPending EMPTY = new SubcontractPending(Map.of(), Map.of());

    public boolean isEmpty() {
        return byId.isEmpty() && byCode.isEmpty();
    }
}
