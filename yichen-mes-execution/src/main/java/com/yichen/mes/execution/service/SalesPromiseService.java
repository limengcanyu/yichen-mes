package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.SalesOpenItemView;
import com.yichen.mes.execution.dto.SalesPromiseRequest;
import com.yichen.mes.execution.stock.SalesPromiseResult;

import java.util.List;

/**
 * 销售承诺（M28）：从 ERP 拉待交销售行 → 用 ATP/CTP 算交期 → 把结果写回 ERP 销售订单行。
 *
 * <p>MES 不落库承诺记录：ERP 的 {@code sales_order_item.promised_date} 是唯一真值源，
 * 两边各存一份必然出现「谁对」的问题。口径见 {@code docs/sales-promise-writeback-design.md}。
 */
public interface SalesPromiseService {

    /** 待交销售行（含已承诺日与 MES 物料映射）；ERP 不可用时抛业务异常，不返回空列表 */
    List<SalesOpenItemView> openItems();

    /** 写回承诺日；失败必须让调用方看见，不能静默成功 */
    SalesPromiseResult promise(SalesPromiseRequest request);
}
