package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.ShortageCheck;

/** 工单齐套校验：统一用领料建议的口径算需求，再对比 ERP 结存 */
public interface ShortageCheckService {

    ShortageCheck check(Long workOrderId);
}
