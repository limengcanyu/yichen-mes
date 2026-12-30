package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外退料请求（ERP M121 契约）：把外协厂没用完的组件退回我方仓库。
 *
 * <p>整单一次提交（一张 MES 退料单 → 一张 ERP 退货单 {@code SCT}），不逐行调用——
 * 逐行会产生多张退货单，财务对账时无法与车间的「一次退料」对上。</p>
 */
@Data
public class ErpSubcontractReturnRequest {

    /** 幂等键 {@code SCS-RET:领料/退料单号}，与发料的 {@code MSI:...} 区分 */
    private String idempotencyKey;

    private LocalDate returnDate;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        /** ERP 侧的组件物料 id（**不是** MES 的 materialId，见 M120 的跨系统 id 教训） */
        private Long materialId;
        private BigDecimal quantity;
        private String batchNo;
    }
}
