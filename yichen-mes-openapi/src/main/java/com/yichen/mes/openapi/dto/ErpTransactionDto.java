package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * ERP 按业务单号反查回来的库存流水（M106 对账）。
 *
 * <p>{@code quantity} 符号沿用 ERP 口径：入库为正、出库为负；{@code costAmount} 是 ERP 记账金额；
 * {@code voucherNo} 为空表示 ERP 侧没有 POSTED 凭证（对账据此报 VOUCHER_MISSING）。
 */
@Data
public class ErpTransactionDto {

    private String bizNo;

    private String transType;

    private String materialId;

    private BigDecimal quantity;

    private BigDecimal costAmount;

    private String bizType;

    private String voucherNo;
}
