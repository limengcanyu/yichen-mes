package com.yichen.mes.execution.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 成品完工时的质量结论（随 WO_COMPLETED 回写 ERP）。
 * 与 ERP 库存流水 quality_status 取值一致：QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FinishedGoodsQuality {

    public static final String QUALIFIED = "QUALIFIED";
    public static final String CONCESSION = "CONCESSION";
    public static final String UNQUALIFIED = "UNQUALIFIED";
    public static final String UNINSPECTED = "UNINSPECTED";

    /** 结论 */
    private String status;

    /** 依据的检验单号，未检验时为空 */
    private String inspectionNo;

    /** 未检验（无质量模块或该工单没有已确认检验单） */
    public static FinishedGoodsQuality uninspected() {
        return new FinishedGoodsQuality(UNINSPECTED, null);
    }
}
