package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.MaterialVarianceView;

/** 工单用料差异：应耗 vs 实耗（已领 − 已退），只呈现不改需求 */
public interface MaterialVarianceService {

    /** 按 ACTIVE BOM 组件逐行算差异，BOM 外的领料进 extraLines */
    MaterialVarianceView byWorkOrder(Long workOrderId);
}
