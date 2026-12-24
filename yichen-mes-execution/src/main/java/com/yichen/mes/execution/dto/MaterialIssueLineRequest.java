package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 领料单行入参 */
@Data
public class MaterialIssueLineRequest {

    private Long materialId;

    private String materialCode;

    /** 需求量，可空 */
    private BigDecimal requiredQty;

    private BigDecimal issueQty;

    /** 可空：空表示不做批次管理（序列号物料必须为空，号走 {@link #serialNos}） */
    private Long batchId;

    /**
     * M67：序列号物料本次发出的号，原样接收用户输入的一串。
     * <p>分隔符认逗号/分号/顿号/换行/制表（与 ERP 同口径），服务端解析后覆写 {@code issueQty}；
     * 非序列号物料传了只记 warn 并忽略，不阻断（用户可能在给还没改成 SERIAL 的物料提前填）。
     */
    private String serialNos;

    private Long operationTaskId;

    private String remark;
}
