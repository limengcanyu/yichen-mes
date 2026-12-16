package com.yichen.mes.execution.stock;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 采购在途端口：算建议采购量时必须扣掉「已下单未到货」，否则每天点一次就重复买。
 *
 * <p>在途 = 已审核采购订单未收货差额 + 未转单请购单量（见 ERP 契约第 13 章）。
 * 与结存不同，这里区分「没有在途」和「查不到」：<b>没有在途返回空 map，查不到抛异常</b>，
 * 调用方必须用 {@code inTransitUnknown} 标记，绝不能在异常时当 0（会重复采购）。
 */
public interface MaterialInTransitPort {

    /** @return materialId → 在途数量；没有在途的物料不出现在结果里 */
    Map<Long, BigDecimal> inTransit(List<Long> materialIds);
}
