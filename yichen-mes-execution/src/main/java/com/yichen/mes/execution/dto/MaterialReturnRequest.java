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

        /** M67：序列号物料要退的号；必须是该领料行已领且未退未废的号，退几个号就是退几件 */
        private String serialNos;

        /** 退料原因（M19）：MATERIAL_DEFECT / PROCESS_CHANGE / OVER_ISSUE / OTHER；不传按 OTHER */
        private String reason;

        private String remark;
    }
}
