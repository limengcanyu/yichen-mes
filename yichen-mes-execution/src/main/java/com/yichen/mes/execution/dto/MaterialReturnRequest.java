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

        private String remark;
    }
}
