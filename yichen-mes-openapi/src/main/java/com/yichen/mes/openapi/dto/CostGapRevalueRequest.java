package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.util.List;

/**
 * 完工成本收口请求（M125）。
 *
 * <p>{@code docNos} 为空 = 扫全部已完成工单；{@code dryRun=true} 只出计划，不发请求、不写库。
 */
@Data
public class CostGapRevalueRequest {

    private List<String> docNos;

    private boolean dryRun;
}
