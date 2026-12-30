package com.yichen.mes.trace.dto;

import lombok.Data;

/** 停用批次（M123）：只有「本地手工建、ERP 无此批号桶」的批次允许停用 */
@Data
public class BatchVoidRequest {

    /** 停用原因，必填；会写进批次备注与 VOID 谱系边 */
    private String reason;
}
