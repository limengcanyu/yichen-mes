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

    /**
     * M123：批量拉多个物料的批次桶（ERP 侧 {@code materialIds} 支持 50 个一批）。
     *
     * <p>领料/倒冲建单前要一次问清整单组件——逐物料请求会把一次报工拖成 N 次往返。
     * 默认实现逐物料转发（给测试与实现方留后路），真实适配器覆写为一次 HTTP。
     *
     * @return 物料 ID → 桶清单（入参物料一律有 key，空清单 = ERP 不按批管理）；
     *         <b>null 表示「没查」</b>（ERP 集成未启用），与「查了零桶」严格区分
     */
    default java.util.Map<Long, List<ErpBatchSnapshot>> fetchAll(java.util.List<Long> materialIds, Long warehouseId) {
        java.util.Map<Long, List<ErpBatchSnapshot>> result = new java.util.LinkedHashMap<>();
        if (materialIds == null) {
            return result;
        }
        for (Long materialId : materialIds) {
            if (materialId == null || result.containsKey(materialId)) {
                continue;
            }
            result.put(materialId, fetch(materialId, warehouseId));
        }
        return result;
    }
}
