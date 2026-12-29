package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * Outbox 主题 MATERIAL_ISSUED 的载荷（由 execution 模块 MaterialIssueServiceImpl 写入）。
 * 一行对应一次 ERP 出库调用，行号参与幂等键，新增字段需两处同步。
 */
@Data
public class MaterialIssuedPayload {

    private String issueDocNo;

    private String workOrderDocNo;

    /**
     * M119 发料场景：NORMAL / SUBCONTRACT。老载荷没有该字段 → 一律按 NORMAL 处理
     * （历史领料单都是普通领料，不能因为多了个字段就把老事件判成委外）。
     */
    private String scene;

    /** M119 委外发料对应的 ERP 委外单号（SC...），普通领料为空 */
    private String subcontractNo;

    private List<Line> lines;

    @Data
    public static class Line {
        private Integer lineNo;
        private Long materialId;
        private BigDecimal quantity;
        private String batchNo;
        /**
         * M67：序列号物料本次出/入库的号（逗号分隔），个数 = quantity。
         * <p>老载荷没有该字段 → 序列号物料会被 ERP 以「必须逐件指定序列号」拒掉，
         * 这些事件本来就是 DEAD，按「红冲重发」处理，不做回填（设计 Q7：不替人决定用哪一件）。
         */
        private String serialNos;
        /** 原领料行主键（M21-B）：成本回写用它定位行；老载荷为空时按单据号+行号反查 */
        private Long issueLineId;
    }
}
