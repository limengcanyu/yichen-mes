package com.yichen.mes.execution.procurement;

import java.util.List;
import java.util.Map;

/**
 * 采购执行进度回查端口：把 PR 单号交给 ERP 换回「审批/转单/入库」进度。
 *
 * <p>只读、可降级：实现抛异常时调用方只标「状态未知」，不阻断页面。
 */
public interface RequisitionProgressPort {

    /** @return docNo → 进度；ERP 未返回的单号不出现在结果里 */
    Map<String, RequisitionProgress> fetch(List<String> docNos);
}
