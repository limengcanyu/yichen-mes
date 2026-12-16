package com.yichen.mes.execution.stock;

import java.math.BigDecimal;

/**
 * 库存查询端口：执行域要用 ERP 结存做领料建议的缺料提示。
 * 由 openapi 模块实现（execution 不能反向依赖 openapi）；ERP 未启用或调用失败一律返回 null，
 * 调用方必须按“未知”处理，不能当成 0（否则会把有货误报成缺料）。
 */
public interface MaterialStockPort {

    /** 该物料在领料仓的结存；未知返回 null */
    BigDecimal onHandQty(Long materialId);
}
