package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 落单结果（M24-C）：一个批次 = 若干工单草稿 + 至多一张请购单。
 *
 * <p>重复落单由「已计划量」抵减挡住（落单后净需求变 0，再点会说没有可落单的行），
 * 不做快照回放：回放会让「工单被删/取消后缺口恢复」的场景再也落不了单。
 */
@Data
public class MrpReleaseResult {

    private String docNo;

    /** SUCCESS / PARTIAL（有跳过行）/ FAILED */
    private String status;

    private LocalDate from;

    private LocalDate to;

    /** 本次落单的围栏天数（0 = 不限），回显给结果弹窗 */
    private Integer fenceDays = 0;

    private List<MrpMakeOrder> makeOrders = new ArrayList<>();

    private List<MrpSkipLine> skipped = new ArrayList<>();

    /** ERP 请购单号；没有采购行时为 null */
    private String requisitionNo;

    private BigDecimal buyQty = BigDecimal.ZERO;

    private Integer buyCount = 0;

    private String message;
}
