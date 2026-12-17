package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** ERP 开放平台「质检判定回写」结果（与 yichen-erp QualityReleaseResponse 字段一一对应） */
@Data
public class QualityReleaseResponse {

    private String bizNo;
    private String fromStatus;
    private String toStatus;
    private BigDecimal quantity;
    private BigDecimal balanceQty;
    /** true 表示 ERP 判断无需变动库存（已在目标状态 / 无入库流水） */
    private boolean skipped;
    /** 跳过原因 */
    private String reason;
    /** true 表示 ERP 幂等命中，本次未重复变动库存 */
    private boolean idempotent;
}
