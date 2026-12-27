package com.yichen.mes.execution.trace;

import java.util.List;

/**
 * ERP 批次来源端口（M112）：追溯域声明契约，实现放在 ERP 集成模块。
 *
 * <p>方向与 {@code MaterialConsumePort} 相反（那个是 execution 声明、trace 实现），
 * 原因相同：{@code trace} 不能依赖 {@code openapi}（那里才有 ERP 客户端），
 * 所以由需要数据的一侧声明接口，由拿得到数据的一侧实现。
 *
 * <p>实现方只做「HTTP 调用 + 字段搬运」，<b>不做任何降级或映射判断</b>：
 * ERP 不可达就让它抛异常，由 {@code ErpBatchMirrorService} 统一转成「返回本地存量 + stale」。
 */
public interface ErpBatchSource {

    /**
     * 拉某物料在某仓的真实批次桶（按 FEFO 排序，<b>不含 DEFAULT</b>）。
     *
     * @return 空列表表示「该物料在本仓不按批次管理或已清零」，不是错误
     */
    List<ErpBatchSnapshot> fetch(Long materialId, Long warehouseId);
}
