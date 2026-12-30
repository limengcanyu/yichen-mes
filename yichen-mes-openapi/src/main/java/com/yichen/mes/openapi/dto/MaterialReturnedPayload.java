package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * Outbox 主题 MATERIAL_RETURNED 的载荷（领料红冲，由 execution 模块 MaterialIssueServiceImpl 写入）。
 * 结构与 MATERIAL_ISSUED 同构，复用 ERP 仓库配置；行号参与幂等键并加 :RET 后缀，与出库键区分。
 */
@Data
public class MaterialReturnedPayload {

    /** 本次要入账的单号：红冲时=原领料单号，退料时=RT 退料单号（幂等键用它） */
    private String issueDocNo;

    /** 被退/被冲的原领料单号：ERP 按它的出库单价回冲成本；旧载荷没有该字段时回落到 issueDocNo */
    private String sourceIssueDocNo;

    private String workOrderDocNo;

    /**
     * M121：发料场景（与 MATERIAL_ISSUED 同名同义）。{@code SUBCONTRACT} 表示这批料是从委外单发出去的，
     * 退料必须走 ERP 委外退货单（{@code SCT}，回冲 1408），不能落到普通反向入库。
     * <p>老载荷没有该字段 → null，按普通退料处理（M119 之前委外发料也走普通出库，历史事件本就该按普通回冲）。</p>
     */
    private String scene;

    /** 委外场景必填：ERP 委外单号（{@code SCxxxx}），退货接口按它定位 */
    private String subcontractNo;

    private List<Line> lines;

    @Data
    public static class Line {
        private Integer lineNo;
        private Long materialId;
        /**
         * M121：物料编码（ERP 口径同源）。委外退货要用它把 MES 领料行映射到 ERP 委外单的组件行——
         * 两边 materialId 不同源（M120 教训），编码才是唯一能对齐的键。普通退料不用它。
         */
        private String materialCode;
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
