package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.MaterialSuggest;

/** 按工单 BOM 生成领料建议（只算不落库） */
public interface MaterialSuggestService {

    MaterialSuggest suggest(Long workOrderId);
}
