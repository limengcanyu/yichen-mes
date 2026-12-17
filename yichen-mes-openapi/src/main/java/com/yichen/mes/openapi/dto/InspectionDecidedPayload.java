package com.yichen.mes.openapi.dto;

import lombok.Data;

/**
 * INSPECTION_DECIDED 事件载荷（MES quality 模块写入，openapi 模块消费）。
 *
 * <p>刻意只放「哪个工单、哪张检验单、判了什么」，不带数量与物料：
 * 物料和仓库由 ERP 按入库流水反查，数量由 ERP 按台账余量决定。
 */
@Data
public class InspectionDecidedPayload {

    private String inspectionNo;
    private Long workOrderId;
    private String workOrderDocNo;
    /** PASS / CONCESSION / FAIL */
    private String decision;
    /** FINAL / IQC / IPQC 等，仅供追溯 */
    private String inspectionType;
    private String batchNo;
    private String confirmedAt;
}
