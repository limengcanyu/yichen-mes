package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** 报废入参（M20）：按领料行报，数量必须 ≤ 可报废量（已发 − 已退 − 已报废） */
@Data
public class MaterialScrapRequest {

    private String remark;

    private List<Line> lines;

    @Data
    public static class Line {

        /** 原领料行主键 */
        private Long issueLineId;

        private BigDecimal qty;

        /** M67：序列号物料要报废的号；必须是该领料行已领且未退未废的号，同一张单内一个号只能报一次 */
        private String serialNos;

        /** 报废原因：MATERIAL_DEFECT / PROCESS_DEFECT / TEST_CONSUME / OTHER；不传按 OTHER */
        private String reason;

        private String remark;
    }
}
