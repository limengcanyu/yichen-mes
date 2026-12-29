package com.yichen.mes.execution.subcontract;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 委外待发量端口：执行域只声明契约，实现放在 openapi 模块（它才拿得到 ERP 开放平台客户端）。
 *
 * <p>M119 发料前同步校验用：委外发料的真正上限在 ERP 委外单的组件待发量，MES 本地不算。
 * 若不前置校验，MES 会先扣本地批次、再把请求异步投给 ERP；ERP 拒绝后 MES 批次已扣、
 * ERP 库存没动，两边账对不上（真机实测：超发 7 件时 MES 本地扣了、ERP 仍 104）。</p>
 *
 * <p>实现方约定：集成未启用、委外单查不到时返回空 Map——调用方据此跳过校验（放行），
 * 由 ERP 侧的权威校验兜底；只有「查得到但读失败」才抛业务异常让用户重试。</p>
 */
public interface SubcontractPendingPort {

    /**
     * 取 ERP 委外单的组件可发数量。
     *
     * @param subcontractNo ERP 委外单号（SC 前缀）
     * @return key=ERP 物料 ID、value=还剩多少可发；查不到返回空 Map（不抛异常）
     */
    Map<Long, BigDecimal> pendingOf(String subcontractNo);
}
