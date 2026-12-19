package com.yichen.mes.execution.stock;

import java.time.LocalDate;
import java.util.List;

/**
 * 销售需求端口：把 ERP 的「待交销售订单行」接进执行域，作为 MRP 毛需求的需求源。
 *
 * <p>契约与 {@link MaterialStockPort} 一致：<b>ERP 不可用返回 null</b>，返回空列表表示「确实没有待交行」。
 * 两者混同会让计划员以为订单全交完了。由 openapi 模块实现（execution 不能反向依赖 openapi）。
 */
public interface SalesDemandPort {

    /** 交期落在 [from, to] 的待交销售行；未知（ERP 未启用 / 调用失败）返回 null */
    List<SalesDemandLine> openSalesItems(LocalDate from, LocalDate to);
}
