package com.yichen.mes.execution.procurement;

import lombok.Data;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 推送指令：一次「生成请购单」= 一个批次，批次号同时作为 ERP 幂等键 */
@Data
public class RequisitionPushCommand {

    /** MES 批次号 RP...，落 ERP external_no */
    private String docNo;

    /** ERP 幂等键，值 = MES-<批次号> */
    private String idempotencyKey;

    /** 外部单号：MES 批次号，ERP 落 external_no，跨系统反查用 */
    private String externalNo;

    private LocalDate requestDate;

    private String remark;

    private List<RequisitionPushLine> lines = new ArrayList<>();
}
