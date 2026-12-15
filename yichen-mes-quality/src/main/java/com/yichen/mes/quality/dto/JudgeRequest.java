package com.yichen.mes.quality.dto;

import lombok.Data;

import java.util.List;

/** 检验判定请求 */
@Data
public class JudgeRequest {
    /** 判定结果：PASS / FAIL / CONCESSION */
    private String result;

    /** CONCESSION 时的审批人 */
    private Long concessionApproverId;

    /** CONCESSION 原因 */
    private String concessionReason;
}
