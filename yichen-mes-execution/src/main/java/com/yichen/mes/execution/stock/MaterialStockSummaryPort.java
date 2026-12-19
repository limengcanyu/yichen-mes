package com.yichen.mes.execution.stock;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 按物料汇总的可用库存端口（M24-B）：MRP 净需求抵减的第一来源。
 *
 * <p>口径：ERP 侧跨仓跨批汇总，<b>只算非限制可用量</b>，质检/冻结不算可用。
 * 与 {@link MaterialInTransitPort} 不同，未知用 <b>null</b> 表达（而非抛异常）：
 * 调用方要整页标记「库存未知」，把每行净需求置空，不能当 0 抵减（会重复采购）。
 * 由 openapi 模块实现（execution 不能反向依赖 openapi）。
 */
public interface MaterialStockSummaryPort {

    /**
     * @param materialIds 物料 id（ERP 物料 id）
     * @return materialId → 可用量；没有台账的物料不出现在结果里（= 结存 0）。
     *         <b>未知（ERP 未启用 / 调用失败）返回 null</b>，空列表入参返回空 map
     */
    Map<Long, BigDecimal> availableByMaterials(List<Long> materialIds);
}
