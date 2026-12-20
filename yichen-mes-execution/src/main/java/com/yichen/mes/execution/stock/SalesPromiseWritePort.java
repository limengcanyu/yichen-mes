package com.yichen.mes.execution.stock;

import java.util.List;

/**
 * 销售承诺写回端口（M28）：execution 只知道自己算出了哪几行哪天能交，
 * 真正落库在 ERP 的销售订单行上（`sales_order_item.promised_date`）。
 *
 * <p>为什么用端口而不是直接调客户端：execution 不依赖 openapi（依赖方向是 openapi → execution），
 * 与 {@link SalesDemandPort} 同一手法。实现失败必须抛异常，**不能吞掉返回空结果**——
 * 页面得知道「没写进去」，不能显示成功。
 */
public interface SalesPromiseWritePort {

    SalesPromiseResult write(String idempotencyKey, List<SalesPromiseLine> lines);
}
