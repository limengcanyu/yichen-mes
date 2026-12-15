package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.List;

/** 批量重投请求 */
@Data
public class OutboxRetryRequest {

    private List<Long> ids;
}
