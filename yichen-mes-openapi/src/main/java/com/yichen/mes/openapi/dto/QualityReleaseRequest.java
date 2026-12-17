package com.yichen.mes.openapi.dto;

import lombok.Data;

/**
 * ERP 开放平台「质检判定回写」请求（与 yichen-erp QualityReleaseRequest 字段一一对应）。
 *
 * <p>不传数量：ERP 按自家台账当前的余量搬库存状态，避免跨系统数量漂移。
 */
@Data
public class QualityReleaseRequest {

    /** 业务幂等键，约定 UD:{检验单号}，符合 ERP 约束 ^[A-Za-z0-9_.:-]{4,128}$ */
    private String idempotencyKey;

    /** 工单号，ERP 用它反查完工入库流水 */
    private String externalNo;

    /** 检验单号 */
    private String inspectionNo;

    /** PASS / CONCESSION / FAIL */
    private String decision;

    private String remark;
}
