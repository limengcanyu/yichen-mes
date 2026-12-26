package com.yichen.mes.openapi.reconcile;

import lombok.Data;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对账看板响应（M106）。
 *
 * <p>{@code erpReachable=false} 表示 ERP 不可达：此时事件层结论仍然有效
 * （{@code EVENT_MISSING} / {@code EVENT_PENDING} 不需要 ERP），流水层与凭证层一律不下结论，
 * 行上的 {@code diffCode} 置 {@code ERP_UNREACHABLE}——ERP 挂了不是账错了，页面要给黄条而不是红条。
 */
@Data
public class ErpReconcileResult {

    private LocalDate from;

    private LocalDate to;

    private boolean erpReachable;

    /** 扫描到的单据数（三类合计） */
    private int scannedDocs;

    /** 扫描到的 Outbox 事件数（不含质检判定事件） */
    private int scannedEvents;

    /** 区间内 doc_no 为空的历史事件数：只提示口径，不参与对账 */
    private int legacyEvents;

    private Summary summary = new Summary();

    private List<ErpReconcileRow> rows;

    @Data
    public static class Summary {

        private int issueCount;

        private int returnCount;

        private int completeCount;

        private int okCount;

        private int diffCount;

        /** 差异码 → 行数，按插入顺序（前端标签按此顺序渲染） */
        private Map<String, Integer> byCode = new LinkedHashMap<>();
    }
}
