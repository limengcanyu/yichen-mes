package com.yichen.mes.execution.service;

/**
 * 工序完工检验守卫（依赖倒置接口）。
 * execution 模块定义接口，quality 模块提供真实实现；
 * 未引入 quality 模块时使用默认放行实现，保证 execution 可独立运行。
 */
public interface OperationInspectionGuard {

    /**
     * 校验工序任务的必检项是否已通过。
     * 未通过应抛 BusinessException(INSPECTION_REQUIRED) 阻止工序完工。
     *
     * @param operationTaskId 工序任务 ID
     * @param inspectionRequired 工序定义是否要求检验
     */
    void assertInspectionPassed(Long operationTaskId, boolean inspectionRequired);
}
