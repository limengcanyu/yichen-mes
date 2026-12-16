package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 子工单展开结果：新建 / 复用 / 更新 / 跳过，四类各一组 */
@Data
public class SubOrderResult {

    private Long rootOrderId;

    private String rootDocNo;

    /** 根工单计划数量 */
    private BigDecimal rootPlanQty;

    private List<SubOrderItem> created = new ArrayList<>();

    private List<SubOrderItem> reused = new ArrayList<>();

    private List<SubOrderItem> updated = new ArrayList<>();

    private List<Skip> skipped = new ArrayList<>();

    /** 本次展开涉及的最大子工单层 */
    private Integer maxLevel;

    /** 提示（口径说明） */
    private List<String> notes = new ArrayList<>();

    @Data
    public static class Skip {

        private Long materialId;

        private String materialCode;

        /** NO_ROUTING / ORDER_STARTED / ZERO_QTY / CYCLE */
        private String reason;

        private String message;

        private Integer bomLevel;
    }
}
