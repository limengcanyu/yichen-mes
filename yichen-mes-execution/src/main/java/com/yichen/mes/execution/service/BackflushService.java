package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.execution.entity.BackflushRecord;

import java.util.List;

/**
 * BOM 倒冲领料：末工序报工提交后按产出自动扣料。
 * 失败不影响报工，只落流水 + 异常事件（对标 SAP 倒冲失败进 COGI 待处理）。
 */
public interface BackflushService extends IService<BackflushRecord> {

    /** 按报工触发倒冲；幂等：同一 reportId 已有 DONE/PARTIAL 记录直接返回，FAILED 可重试 */
    BackflushRecord run(Long reportId);

    /** 倒冲差异补领：对 PARTIAL/FAILED 流水按工单累计缺口补扣，库存不足只补到能补的量 */
    BackflushRecord supplement(Long id);

    /** 工单倒冲流水（新→旧） */
    List<BackflushRecord> listByWorkOrder(Long workOrderId);
}
