package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 预测行的冲销预览（M25）：这张预测现在被哪些销售单冲掉多少、还剩多少。
 *
 * <p>实时计算（与 MRP 同一个窗口和同一套贪婪规则），不读任何冲销记录表。
 * ERP 不可用时 {@code erpMissing=true} —— 不能把「查不到」显示成「未被冲销」。
 */
@Data
public class MrpDemandConsumption {

    private Long id;

    private String docNo;

    private Long materialId;

    private String materialCode;

    private String materialName;

    private LocalDate demandDate;

    /** 预测数量 */
    private BigDecimal quantity;

    /** 当前配置的冲销窗口（天，0 = 只冲同日） */
    private Integer consumeDays;

    private BigDecimal consumedQty;

    private BigDecimal remainingQty;

    private boolean erpMissing;

    private List<Hit> hits = new ArrayList<>();

    @Data
    public static class Hit {

        private String orderNo;

        /** 销售行需求日 */
        private LocalDate demandDate;

        /** 本单冲掉的量 */
        private BigDecimal qty;
    }
}
