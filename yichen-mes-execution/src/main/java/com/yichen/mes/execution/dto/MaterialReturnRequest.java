package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** 退料入参：按行退，数量必须 ≤ 该行可退量 */
@Data
public class MaterialReturnRequest {

    private String remark;

    private List<Line> lines;

    @Data
    public static class Line {

        /** 原领料行主键 */
        private Long issueLineId;

        private BigDecimal qty;

        /** 退料原因（M19）：MATERIAL_DEFECT / PROCESS_CHANGE / OVER_ISSUE / OTHER；不传按 OTHER */
        private String reason;

        private String remark;
    }
}
