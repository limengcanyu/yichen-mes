package com.yichen.mes.execution.trace;

import java.util.List;

/**
 * ERP 批次可用范围端口（M123）：执行域声明契约，实现放在追溯域（trace 拿到批次台账与镜像能力）。
 *
 * <p>方向与 {@link MaterialConsumePort} 相反、与 {@link ErpBatchSource} 相同——都是「谁要数据谁声明」：
 * {@code execution} 不能依赖 {@code trace} / {@code openapi}，所以由它声明、由能落库或能发 HTTP 的一侧实现。
 *
 * <p><b>实现方必须自己兜住异常</b>，不能抛：这是「领料前的查询类校验」，
 * ERP 一次抖动不该让车间开不出领料单（与 M112 / M121 同一口径）。
 * 拿不到就返回 {@link ErpBatchScope#unknown(String)}，让调用方按「未校验」放行并留痕。
 */
public interface ErpBatchScopePort {

    /**
     * 解析一组物料在发料仓的 ERP 批次可用范围。
     *
     * <p>一次调用覆盖整单组件（ERP 侧 {@code materialIds} 支持 50 个一批），
     * 不做「每行一次」——一张倒冲单常有 5~20 个组件，逐行请求会把一次报工拖成 20 次往返。
     *
     * @param materialIds 本单涉及的组件物料（去重后传）
     * @param warehouseId 发料仓，可空（空则用配置的默认发料仓）
     * @return 永不返回 null；查询失败返回 {@code UNKNOWN} 并带原因
     */
    ErpBatchScope resolve(List<Long> materialIds, Long warehouseId);
}
